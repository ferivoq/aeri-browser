// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

#include "chrome/browser/aeri/android/aeri_request_blocker.h"

#include <algorithm>
#include <array>
#include <cstdint>
#include <memory>
#include <optional>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

#include "base/android/callback_android.h"
#include "base/android/jni_array.h"
#include "base/android/jni_string.h"
#include "base/containers/flat_map.h"
#include "base/containers/flat_set.h"
#include "base/files/file_path.h"
#include "base/files/file_util.h"
#include "base/functional/bind.h"
#include "base/location.h"
#include "base/memory/self_deleting.h"
#include "base/memory/weak_ptr.h"
#include "base/no_destructor.h"
#include "base/strings/string_split.h"
#include "base/strings/string_util.h"
#include "base/task/thread_pool.h"
#include "components/subresource_filter/core/common/first_party_origin.h"
#include "components/subresource_filter/core/common/indexed_ruleset.h"
#include "components/subresource_filter/core/common/load_policy.h"
#include "components/subresource_filter/tools/rule_parser/rule_parser.h"
#include "components/url_pattern_index/proto/rules.pb.h"
#include "content/public/browser/navigation_controller.h"
#include "content/public/browser/navigation_entry.h"
#include "content/public/browser/navigation_handle.h"
#include "content/public/browser/navigation_throttle.h"
#include "content/public/browser/navigation_throttle_registry.h"
#include "content/public/browser/reload_type.h"
#include "content/public/browser/render_frame_host.h"
#include "content/public/browser/web_contents.h"
#include "content/public/browser/web_contents_observer.h"
#include "content/public/browser/web_contents_user_data.h"
#include "mojo/public/cpp/bindings/remote.h"
#include "mojo/public/cpp/bindings/self_owned_receiver.h"
#include "net/base/net_errors.h"
#include "net/base/registry_controlled_domains/registry_controlled_domain.h"
#include "net/url_request/redirect_info.h"
#include "services/network/public/cpp/resource_request.h"
#include "services/network/public/cpp/self_deleting_url_loader_factory.h"
#include "services/network/public/cpp/url_loader_completion_status.h"
#include "services/network/public/cpp/url_loader_factory_builder.h"
#include "services/network/public/mojom/early_hints.mojom.h"
#include "services/network/public/mojom/url_loader.mojom.h"
#include "services/network/public/mojom/url_response_head.mojom.h"
#include "ui/base/page_transition_types.h"
#include "url/gurl.h"
#include "url/origin.h"

#include "chrome/browser/aeri/android/adblock_jni/AeriAdBlockBridge_jni.h"

namespace aeri {
namespace {

namespace filter = subresource_filter;
namespace rules = url_pattern_index::proto;
namespace domains = net::registry_controlled_domains;
using Destination = network::mojom::RequestDestination;

constexpr int kAds = 1;
constexpr int kTrackers = 2;
constexpr int kCookieNotices = 4;
constexpr int kHarmful = 8;
constexpr int kDefaultSiteOptions = kAds | kTrackers;
constexpr std::array<int, 4> kCategories = {kAds, kTrackers, kCookieNotices,
                                           kHarmful};
constexpr size_t kMaxListBytes = 20 * 1024 * 1024;
constexpr size_t kMaxAdSelectors = 512;

class Ruleset {
 public:
  explicit Ruleset(base::span<const uint8_t> indexed)
      : bytes_(indexed.begin(), indexed.end()) {}

  const filter::IndexedRulesetMatcher& matcher() const {
    // The style matcher caches per-origin data on its creating sequence.
    // Bind it on the browser sequence after the worker publishes the bytes.
    if (!matcher_) {
      matcher_.emplace(bytes_);
    }
    return *matcher_;
  }

 private:
  std::vector<uint8_t> bytes_;
  mutable std::optional<filter::IndexedRulesetMatcher> matcher_;
};

enum PopupScriptlet : uint8_t {
  kAbortOnOpen = 1 << 0,
  kPreventWindowOpen = 1 << 1,
  kAllPopupScriptlets = kAbortOnOpen | kPreventWindowOpen,
};

struct PopupRule {
  std::vector<std::string> included;
  std::vector<std::string> excluded;
  uint8_t scriptlets;
  bool exception;
};

struct Rulesets {
  std::array<std::unique_ptr<Ruleset>, kCategories.size()> categories;
  std::unique_ptr<Ruleset> documents;
  std::unique_ptr<Ruleset> popup_destinations;
  std::unique_ptr<Ruleset> cosmetic_exceptions;
  std::vector<PopupRule> popups;
  int count = 0;
};

std::optional<PopupRule> ReadPopupRule(std::string_view line) {
  constexpr std::string_view kRuleMarker = "##+js(";
  constexpr std::string_view kExceptionMarker = "#@#+js(";
  const bool exception = line.contains(kExceptionMarker);
  const auto marker = exception ? kExceptionMarker : kRuleMarker;
  const size_t marker_position = line.find(marker);
  if (marker_position == std::string_view::npos || !line.ends_with(')')) {
    return std::nullopt;
  }

  auto call = line.substr(marker_position + marker.size());
  call.remove_suffix(1);
  auto [name, argument] = base::SplitStringOnce(call, ',').value_or(
      std::pair(call, std::string_view()));
  name = base::TrimWhitespaceASCII(name, base::TRIM_ALL);
  argument = base::TrimWhitespaceASCII(argument, base::TRIM_ALL);

  uint8_t scriptlets;
  if ((name == "aopr" || name == "abort-on-property-read") &&
      (argument == "open" || argument == "window.open")) {
    scriptlets = kAbortOnOpen;
  } else if ((name == "nowoif" || name == "no-window-open-if" ||
              name == "prevent-window-open") &&
             argument.empty()) {
    scriptlets = kPreventWindowOpen;
  } else if (exception && call.empty()) {
    scriptlets = kAllPopupScriptlets;
  } else {
    // The list selects a native behavior. It never supplies executable code.
    return std::nullopt;
  }

  PopupRule rule{{}, {}, scriptlets, exception};
  for (auto scope : base::SplitStringPiece(line.substr(0, marker_position), ",",
                                           base::TRIM_WHITESPACE,
                                           base::SPLIT_WANT_NONEMPTY)) {
    const bool excluded = scope.starts_with('~');
    if (excluded) {
      scope.remove_prefix(1);
    }
    const auto domain =
        scope.ends_with(".*") ? scope.substr(0, scope.size() - 2) : scope;
    if (domain.empty() || domain.starts_with('.') || domain.ends_with('.') ||
        domain.find_first_not_of("abcdefghijklmnopqrstuvwxyz"
                                 "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.-") !=
            std::string_view::npos) {
      return std::nullopt;
    }
    auto& scopes = excluded ? rule.excluded : rule.included;
    scopes.push_back(base::ToLowerASCII(scope));
  }
  // A downloaded rule must name sites explicitly before it can affect them.
  if (rule.included.empty()) {
    return std::nullopt;
  }
  return rule;
}

bool MatchesPopupRules(const GURL& url, const std::vector<PopupRule>& rules) {
  if (rules.empty() || !url.SchemeIsHTTPOrHTTPS() || !url.has_host()) {
    return false;
  }
  auto host = url.host();
  const auto registry =
      domains::GetRegistry(url, domains::INCLUDE_UNKNOWN_REGISTRIES,
                           domains::EXCLUDE_PRIVATE_REGISTRIES)
          .value_or(std::string_view());
  const auto entity = !registry.empty() && registry.size() < host.size()
                          ? host.substr(0, host.size() - registry.size() - 1)
                          : std::string_view();
  if (host.ends_with('.')) {
    host.remove_suffix(1);
  }
  const auto matches = [host, entity](std::string_view scope) {
    auto value = host;
    if (scope.ends_with(".*")) {
      scope.remove_suffix(2);
      value = entity;
    }
    return value == scope ||
           (value.size() > scope.size() && value.ends_with(scope) &&
            value[value.size() - scope.size() - 1] == '.');
  };

  uint8_t blocked = 0;
  uint8_t excepted = 0;
  for (const auto& rule : rules) {
    if (std::ranges::any_of(rule.included, matches) &&
        !std::ranges::any_of(rule.excluded, matches)) {
      (rule.exception ? excepted : blocked) |= rule.scriptlets;
    }
  }
  return (blocked & ~excepted) != 0;
}

struct DocumentRule {
  std::string pattern;
  bool disabled;
};

std::optional<DocumentRule> ReadDocumentRule(std::string_view line) {
  const bool exception = line.starts_with("@@");
  if (exception) {
    line.remove_prefix(2);
  }
  auto [pattern, options] = base::SplitStringOnce(line, '$').value_or(
      std::pair(line, std::string_view()));
  bool document = false;
  bool disabled = false;
  bool match_case = false;
  for (auto option : base::SplitStringPiece(options, ",", base::KEEP_WHITESPACE,
                                            base::SPLIT_WANT_NONEMPTY)) {
    if (option == "doc" || option == "document" || option == "all") {
      document = true;
    } else if (option == "badfilter") {
      disabled = true;
    } else if (option == "match-case") {
      match_case = true;
    } else {
      // Dropping a restriction would broaden the block.
      return std::nullopt;
    }
  }

  const bool host_anchored = pattern.starts_with("||");
  if (!host_anchored && !pattern.starts_with("|https://") &&
      !pattern.starts_with("|http://")) {
    return std::nullopt;
  }
  const auto address =
      pattern.substr(host_anchored ? 2 : pattern.find("://") + 3);
  const size_t host_end = address.find_first_of("^/:|?#*");
  const auto host = address.substr(0, host_end);
  if (host_end == std::string_view::npos || address[host_end] == '*' ||
      !host.contains('.') ||
      host.find_first_not_of("abcdefghijklmnopqrstuvwxyz"
                             "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.-") !=
          std::string_view::npos) {
    return std::nullopt;
  }
  // A bare hostname filter has strict blocking semantics. Longer patterns
  // need an explicit document option.
  if (!document && (!host_anchored || address.substr(host_end) != "^")) {
    return std::nullopt;
  }
  if (!document && match_case) {
    return std::nullopt;
  }

  std::string normalized(exception ? "@@" : "");
  normalized.append(pattern);
  if (match_case) {
    normalized.append("$match-case");
  }
  return DocumentRule{std::move(normalized), disabled};
}

bool IsLiteralDomain(std::string_view domain) {
  return domain.contains('.') && !domain.starts_with('.') &&
         !domain.ends_with('.') &&
         domain.find_first_not_of(
             "abcdefghijklmnopqrstuvwxyz"
             "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.-") ==
             std::string_view::npos;
}

std::optional<std::string> NormalizeNetworkOptions(std::string_view line) {
  const auto parts = base::RSplitStringOnce(line, '$');
  if (!parts || parts->second.empty() || line.ends_with('/')) {
    return std::nullopt;
  }
  std::string normalized(parts->first);
  normalized.push_back('$');
  bool changed = false;
  std::string_view separator;
  for (auto option : base::SplitStringPiece(
           parts->second, ",", base::KEEP_WHITESPACE, base::SPLIT_WANT_ALL)) {
    normalized.append(separator);
    separator = ",";
    auto name = option;
    bool negated = name.starts_with('~');
    if (negated) {
      name.remove_prefix(1);
    }

    if (name.starts_with("from=") || name.starts_with("domain=")) {
      const auto list = name.substr(name.find('=') + 1);
      if (negated || !std::ranges::all_of(base::SplitStringPiece(
                                              list, "|", base::KEEP_WHITESPACE,
                                              base::SPLIT_WANT_ALL),
                                          [](auto scope) {
                                            if (scope.starts_with('~')) {
                                              scope.remove_prefix(1);
                                            }
                                            return IsLiteralDomain(scope);
                                          })) {
        return std::nullopt;
      }
      normalized.append("domain=").append(list);
      changed |= name.starts_with("from=");
      continue;
    }

    std::string_view replacement;
    if (name == "3p") {
      replacement = "third-party";
    } else if (name == "1p" || name == "first-party") {
      replacement = "third-party";
      negated = !negated;
    } else if (name == "xhr") {
      replacement = "xmlhttprequest";
    } else if (name == "css") {
      replacement = "stylesheet";
    } else if (name == "frame") {
      replacement = "subdocument";
    } else if (name == "doc") {
      replacement = "document";
    } else if (name == "ehide") {
      replacement = "elemhide";
    }
    if (replacement.empty()) {
      normalized.append(option);
    } else {
      changed = true;
      if (negated) {
        normalized.push_back('~');
      }
      normalized.append(replacement);
    }
  }
  return changed ? std::optional<std::string>(std::move(normalized))
                 : std::nullopt;
}

bool IsSiteAdSelector(const filter::StyleRule& style) {
  const auto& selector = style.selector;
  return !style.domains.empty() &&
         std::ranges::all_of(style.domains, IsLiteralDomain) &&
         selector.size() <= 400 && !selector.starts_with('+') &&
         !selector.starts_with('@') && !selector.starts_with('^') &&
         !selector.contains("/*") &&
         selector.find_first_of("{};\\") == std::string::npos;
}

Rulesets IndexLists(const std::vector<std::string>& paths,
                   const std::vector<int32_t>& categories) {
  filter::RuleParser parser;
  std::array<filter::RulesetIndexer, kCategories.size()> indexers = {
      filter::RulesetIndexer(0), filter::RulesetIndexer(0),
      filter::RulesetIndexer(0), filter::RulesetIndexer(0)};
  std::array<bool, kCategories.size()> indexed = {};
  filter::RulesetIndexer popup_destinations(0);
  bool indexed_popups = false;
  filter::RulesetIndexer cosmetic_exceptions(0);
  bool indexed_cosmetic_exceptions = false;
  std::vector<std::string> document_rules;
  base::flat_set<std::string> disabled_document_rules;
  Rulesets result;
  for (size_t file = 0; file < paths.size(); ++file) {
    const auto& path = paths[file];
    std::string contents;
    if (!base::ReadFileToStringWithMaxSize(base::FilePath(path), &contents,
                                          kMaxListBytes)) {
      continue;
    }
    int conditional_depth = 0;
    for (auto line : base::SplitStringPiece(contents, "\n", base::TRIM_WHITESPACE,
                                           base::SPLIT_WANT_NONEMPTY)) {
      if (line.starts_with("!#if ")) {
        ++conditional_depth;
      } else if (line == "!#endif" && conditional_depth > 0) {
        --conditional_depth;
      }
      // Platform-specific branches and includes need a separate preprocessor.
      if (conditional_depth > 0 || line.starts_with('!') ||
          line.starts_with('#') || line.starts_with('[') || line.size() > 4096) {
        continue;
      }

      if (categories[file] & kAds) {
        if (auto popup = ReadPopupRule(line)) {
          result.popups.push_back(std::move(*popup));
          ++result.count;
          continue;
        }
      }

      std::string hosts_rule;
      if (line.starts_with("127.0.0.1 ") || line.starts_with("0.0.0.0 ") ||
          line.starts_with("127.0.0.1\t") || line.starts_with("0.0.0.0\t")) {
        auto domains = base::SplitStringPiece(line, " \t", base::TRIM_WHITESPACE,
                                              base::SPLIT_WANT_NONEMPTY);
        if (domains.size() < 2 || !domains[1].contains('.') ||
            domains[1].find_first_not_of(
                "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.-") !=
                std::string_view::npos) {
          continue;
        }
        hosts_rule = "||" + std::string(domains[1]) + "^";
        line = hosts_rule;
      }
      if (categories[file] & kHarmful) {
        if (auto document = ReadDocumentRule(line)) {
          if (document->disabled) {
            disabled_document_rules.insert(std::move(document->pattern));
          } else {
            document_rules.push_back(std::move(document->pattern));
          }
        }
      }
      const auto type = parser.Parse(line);
      if (type == rules::RULE_TYPE_STYLE) {
        const auto& style = parser.style_rule();
        if ((categories[file] & kAds) && IsSiteAdSelector(style) &&
            indexers.front().AddStyleRuleFromProto(style.ToProtobuf())) {
          indexed.front() = true;
          ++result.count;
        }
        continue;
      }
      if (type != rules::RULE_TYPE_URL) {
        const auto normalized = NormalizeNetworkOptions(line);
        if (!normalized || parser.Parse(*normalized) != rules::RULE_TYPE_URL) {
          continue;
        }
      }
      auto rule = parser.url_rule().ToProtobuf();
      bool added = false;
      if ((categories[file] & kAds) &&
          (rule.activation_types() & rules::ACTIVATION_TYPE_ELEMHIDE)) {
        auto exception = rule;
        // The index has no ELEMHIDE activation type. Keep these exceptions
        // in a dedicated document index so they cannot disable requests.
        exception.set_activation_types(rules::ACTIVATION_TYPE_DOCUMENT);
        exception.set_element_types(rules::ELEMENT_TYPE_UNSPECIFIED);
        added = cosmetic_exceptions.AddUrlRule(exception);
        indexed_cosmetic_exceptions |= added;
        rule.set_activation_types(rule.activation_types() &
                                  ~rules::ACTIVATION_TYPE_ELEMHIDE);
      }
      if ((categories[file] & kAds) &&
          (rule.element_types() & rules::ELEMENT_TYPE_POPUP)) {
        auto popup_rule = rule;
        // Chromium parses POPUP but omits it from the network index. Only
        // explicit popup rules enter this separate index as synthetic OTHER.
        popup_rule.set_element_types(rules::ELEMENT_TYPE_OTHER);
        popup_rule.set_activation_types(rules::ACTIVATION_TYPE_UNSPECIFIED);
        const bool added_popup = popup_destinations.AddUrlRule(popup_rule);
        indexed_popups |= added_popup;
        added |= added_popup;
        rule.set_element_types(rule.element_types() &
                               ~rules::ELEMENT_TYPE_POPUP);
      }
      if (!rule.element_types() && !rule.activation_types()) {
        result.count += added;
        continue;
      }
      for (size_t category = 0; category < kCategories.size(); ++category) {
        if ((categories[file] & kCategories[category]) &&
            indexers[category].AddUrlRule(rule)) {
          indexed[category] = true;
          added = true;
        }
      }
      if (added) {
        ++result.count;
      }
    }
  }
  for (size_t category = 0; category < kCategories.size(); ++category) {
    if (!indexed[category]) {
      continue;
    }
    auto& indexer = indexers[category];
    indexer.Finish();
    result.categories[category] = std::make_unique<Ruleset>(indexer.data());
  }
  if (indexed_popups) {
    popup_destinations.Finish();
    result.popup_destinations =
        std::make_unique<Ruleset>(popup_destinations.data());
  }
  if (indexed_cosmetic_exceptions) {
    cosmetic_exceptions.Finish();
    result.cosmetic_exceptions =
        std::make_unique<Ruleset>(cosmetic_exceptions.data());
  }
  filter::RulesetIndexer documents(0);
  bool indexed_documents = false;
  for (const auto& pattern : document_rules) {
    if (!disabled_document_rules.contains(pattern) &&
        parser.Parse(pattern) == rules::RULE_TYPE_URL &&
        documents.AddUrlRule(parser.url_rule().ToProtobuf())) {
      indexed_documents = true;
      ++result.count;
    }
  }
  if (indexed_documents) {
    documents.Finish();
    result.documents = std::make_unique<Ruleset>(documents.data());
  }
  return result;
}

// The factory, JNI entry point, and the indexing reply run on the browser UI
// sequence. The worker returns a complete replacement snapshot.
struct State {
  uint64_t generation = 0;
  bool navigation_protection_enabled = false;
  Rulesets rules;
  base::flat_map<url::Origin, int> site_options;
  base::flat_map<url::Origin, int> private_site_options;
};

State& GetState() {
  static base::NoDestructor<State> state;
  return *state;
}

class HarmfulSiteThrottle final : public content::NavigationThrottle {
 public:
  explicit HarmfulSiteThrottle(content::NavigationThrottleRegistry& registry)
      : NavigationThrottle(registry) {}

  ThrottleCheckResult WillStartRequest() override { return CheckDestination(); }
  ThrottleCheckResult WillRedirectRequest() override {
    return CheckDestination();
  }
  const char* GetNameForLogging() override { return "AeriHarmfulSiteThrottle"; }

 private:
  ThrottleCheckResult CheckDestination() {
    const GURL& url = navigation_handle()->GetURL();
    const auto& documents = GetState().rules.documents;
    if (!documents || !url.SchemeIsHTTPOrHTTPS()) {
      return PROCEED;
    }
    // This index contains only document rules. OTHER is the matcher's
    // synthetic resource type here, since it has no top-level document type.
    return documents->matcher().GetLoadPolicyForResourceLoad(
               url, filter::FirstPartyOrigin(url::Origin::Create(url)),
               rules::ELEMENT_TYPE_OTHER, false,
               nullptr) == filter::LoadPolicy::DISALLOW
               ? BLOCK_REQUEST
               : PROCEED;
  }
};

rules::ElementType ElementType(const network::ResourceRequest& request,
                               bool subframe_navigation) {
  if (subframe_navigation) {
    return rules::ELEMENT_TYPE_SUBDOCUMENT;
  }
  switch (request.destination) {
    case Destination::kScript:
    case Destination::kWorker:
    case Destination::kSharedWorker:
    case Destination::kServiceWorker:
      return rules::ELEMENT_TYPE_SCRIPT;
    case Destination::kImage:
      return rules::ELEMENT_TYPE_IMAGE;
    case Destination::kStyle:
      return rules::ELEMENT_TYPE_STYLESHEET;
    case Destination::kFont:
      return rules::ELEMENT_TYPE_FONT;
    case Destination::kAudio:
    case Destination::kVideo:
    case Destination::kTrack:
      return rules::ELEMENT_TYPE_MEDIA;
    case Destination::kObject:
    case Destination::kEmbed:
      return rules::ELEMENT_TYPE_OBJECT;
    case Destination::kIframe:
    case Destination::kFrame:
      return rules::ELEMENT_TYPE_SUBDOCUMENT;
    default:
      if (request.is_fetch_like_api) {
        return rules::ELEMENT_TYPE_XMLHTTPREQUEST;
      }
      return request.keepalive ? rules::ELEMENT_TYPE_PING
                               : rules::ELEMENT_TYPE_OTHER;
  }
}

// Factories hold a weak reference for just the troubleshooting document.
class BlockingReload final : public content::WebContentsObserver,
                             public content::WebContentsUserData<BlockingReload> {
 public:
  static bool CanStart(content::WebContents* contents) {
    if (!contents || contents->IsBeingDestroyed()) {
      return false;
    }
    auto& controller = contents->GetController();
    const auto* entry = controller.GetLastCommittedEntry();
    return entry && !controller.GetPendingEntry() && !entry->GetHasPostData() &&
           entry->GetURL().SchemeIsHTTPOrHTTPS();
  }

  bool Start() {
    if (!CanStart(web_contents())) {
      return false;
    }
    auto& controller = web_contents()->GetController();
    content::NavigationController::LoadURLParams params(
        controller.GetLastCommittedEntry()->GetURL());
    params.reload_type = content::ReloadType::BYPASSING_CACHE;
    params.transition_type = ui::PAGE_TRANSITION_RELOAD;
    auto navigation = controller.LoadURLWithParams(params);
    if (!navigation) {
      return false;
    }
    Reset();
    navigation_id_ = navigation->GetNavigationId();
    page_id_ = navigation->GetNextPageUkmSourceId();
    origin_ = url::Origin::Create(params.url);
    return true;
  }

  bool IsCurrentDocument() const {
    return navigation_id_ == web_contents()->GetPrimaryMainFrame()->GetNavigationId();
  }

  static base::WeakPtr<BlockingReload> ForFactory(
      content::RenderFrameHost* frame,
      int64_t page_id,
      bool is_subframe_navigation,
      const url::Origin& top_frame) {
    if (!frame) {
      return {};
    }
    auto* root = frame->GetOutermostMainFrame();
    auto* contents = content::WebContents::FromRenderFrameHost(root);
    auto* state = contents ? FromWebContents(contents) : nullptr;
    if (!state || !state->navigation_id_ || state->origin_ != top_frame) {
      return {};
    }
    // The factory for a committing document has its new page ID before the
    // RenderFrameHost reports the new committed navigation.
    if (page_id == state->page_id_ ||
        (is_subframe_navigation && root == contents->GetPrimaryMainFrame() &&
         state->IsCurrentDocument())) {
      return state->weak_factory_.GetWeakPtr();
    }
    return {};
  }

 private:
  friend class content::WebContentsUserData<BlockingReload>;

  explicit BlockingReload(content::WebContents* contents)
      : content::WebContentsObserver(contents),
        content::WebContentsUserData<BlockingReload>(*contents) {}

  void DidStartNavigation(content::NavigationHandle* navigation) override {
    if (navigation->IsInPrimaryMainFrame() && !navigation->IsSameDocument() &&
        navigation_id_ != navigation->GetNavigationId()) {
      Reset();
    }
  }

  void DidFinishNavigation(content::NavigationHandle* navigation) override {
    if (navigation_id_ == navigation->GetNavigationId() &&
        (!navigation->HasCommitted() || navigation->IsErrorPage() ||
         origin_ != url::Origin::Create(navigation->GetURL()))) {
      Reset();
    }
  }

  void Reset() {
    weak_factory_.InvalidateWeakPtrs();
    navigation_id_.reset();
  }

  std::optional<int64_t> navigation_id_;
  int64_t page_id_ = 0;
  url::Origin origin_;
  base::WeakPtrFactory<BlockingReload> weak_factory_{this};
  WEB_CONTENTS_USER_DATA_KEY_DECL();
};

WEB_CONTENTS_USER_DATA_KEY_IMPL(BlockingReload);

bool ShouldBlock(const GURL& url,
                 const filter::FirstPartyOrigin& party,
                 const url::Origin& top_frame,
                 bool off_the_record,
                 rules::ElementType type,
                 bool bypass) {
  const State& state = GetState();
  if (state.rules.count == 0 || !url.SchemeIsHTTPOrHTTPS() ||
      !party.origin().GetURL().SchemeIsHTTPOrHTTPS()) {
    return false;
  }
  const auto& options = off_the_record ? state.private_site_options
                                      : state.site_options;
  const auto entry = options.find(top_frame);
  const int site_options =
      entry == options.end() ? kDefaultSiteOptions : entry->second;
  const int enabled = kHarmful | (bypass ? 0 : site_options);
  for (size_t category = 0; category < kCategories.size(); ++category) {
    const auto& ruleset = state.rules.categories[category];
    if (!(enabled & kCategories[category]) || !ruleset) {
      continue;
    }
    const auto& matcher = ruleset->matcher();
    const GURL document = party.origin().GetURL();
    if (matcher.ShouldDisableFilteringForDocument(
            document, party.origin(), rules::ACTIVATION_TYPE_DOCUMENT)) {
      continue;
    }
    const bool disable_generic = matcher.ShouldDisableFilteringForDocument(
        document, party.origin(), rules::ACTIVATION_TYPE_GENERICBLOCK);
    if (matcher.GetLoadPolicyForResourceLoad(
            url, party, type, disable_generic, nullptr) ==
        filter::LoadPolicy::DISALLOW) {
      return true;
    }
  }
  return false;
}

class RedirectFilter final : public network::mojom::URLLoaderClient {
 public:
  RedirectFilter(mojo::PendingRemote<network::mojom::URLLoaderClient> client,
                 const url::Origin& origin,
                 const url::Origin& top_frame,
                 bool off_the_record,
                 rules::ElementType type,
                 base::WeakPtr<BlockingReload> bypass)
      : client_(std::move(client)),
        party_(origin),
        top_frame_(top_frame),
        off_the_record_(off_the_record),
        type_(type),
        bypass_(std::move(bypass)) {}

  void Track(mojo::SelfOwnedReceiverRef<network::mojom::URLLoaderClient> receiver) {
    receiver_ = std::move(receiver);
  }

  void OnReceiveEarlyHints(network::mojom::EarlyHintsPtr hints) override {
    client_->OnReceiveEarlyHints(std::move(hints));
  }

  void OnReceiveResponse(network::mojom::URLResponseHeadPtr head,
                         mojo::ScopedDataPipeConsumerHandle body,
                         std::optional<mojo_base::BigBuffer> metadata) override {
    client_->OnReceiveResponse(std::move(head), std::move(body), std::move(metadata));
  }

  void OnReceiveRedirect(const net::RedirectInfo& redirect,
                         network::mojom::URLResponseHeadPtr head) override {
    if (ShouldBlock(redirect.new_url, party_, top_frame_, off_the_record_, type_,
                    static_cast<bool>(bypass_))) {
      OnComplete(network::URLLoaderCompletionStatus(net::ERR_BLOCKED_BY_CLIENT));
      receiver_->Close();
      return;
    }
    client_->OnReceiveRedirect(redirect, std::move(head));
  }

  void OnUploadProgress(int64_t current_position,
                        int64_t total_size,
                        base::OnceClosure callback) override {
    client_->OnUploadProgress(current_position, total_size, std::move(callback));
  }

  void OnTransferSizeUpdated(int32_t delta) override {
    client_->OnTransferSizeUpdated(delta);
  }

  void OnComplete(const network::URLLoaderCompletionStatus& status) override {
    client_->OnComplete(status);
  }

 private:
  mojo::Remote<network::mojom::URLLoaderClient> client_;
  mojo::SelfOwnedReceiverRef<network::mojom::URLLoaderClient> receiver_;
  const filter::FirstPartyOrigin party_;
  const url::Origin top_frame_;
  const bool off_the_record_;
  const rules::ElementType type_;
  const base::WeakPtr<BlockingReload> bypass_;
};

class RequestBlockerFactory final : public network::SelfDeletingURLLoaderFactory {
 public:
  RequestBlockerFactory(
      mojo::PendingReceiver<network::mojom::URLLoaderFactory> receiver,
      mojo::PendingRemote<network::mojom::URLLoaderFactory> next,
      const url::Origin& initiator,
      const url::Origin& top_frame,
      bool off_the_record,
      bool subframe_navigation,
      base::WeakPtr<BlockingReload> bypass,
      base::SelfDeletingPassKey key)
      : SelfDeletingURLLoaderFactory(std::move(receiver), key),
        next_(std::move(next)),
        initiator_(initiator),
        top_frame_(top_frame),
        off_the_record_(off_the_record),
        subframe_navigation_(subframe_navigation),
        bypass_(std::move(bypass)) {
    next_.set_disconnect_handler(
        base::BindOnce(&RequestBlockerFactory::Disconnect, base::Unretained(this)));
  }

  void CreateLoaderAndStart(
      mojo::PendingReceiver<network::mojom::URLLoader> loader,
      int32_t request_id,
      uint32_t options,
      const network::ResourceRequest& request,
      mojo::PendingRemote<network::mojom::URLLoaderClient> client,
      const net::MutableNetworkTrafficAnnotationTag& annotation) override {
    const url::Origin origin = request.request_initiator.value_or(initiator_);
    if (GetState().rules.count && origin.GetURL().SchemeIsHTTPOrHTTPS()) {
      const auto type = ElementType(request, subframe_navigation_);
      if (ShouldBlock(request.url, filter::FirstPartyOrigin(origin), top_frame_,
                      off_the_record_, type, static_cast<bool>(bypass_))) {
        mojo::Remote<network::mojom::URLLoaderClient> denied(std::move(client));
        denied->OnComplete(
            network::URLLoaderCompletionStatus(net::ERR_BLOCKED_BY_CLIENT));
        return;
      }
      auto redirect_filter = std::make_unique<RedirectFilter>(
          std::move(client), origin, top_frame_, off_the_record_, type, bypass_);
      auto* filter_ptr = redirect_filter.get();
      auto receiver = client.InitWithNewPipeAndPassReceiver();
      filter_ptr->Track(mojo::MakeSelfOwnedReceiver(std::move(redirect_filter),
                                                   std::move(receiver)));
    }
    next_->CreateLoaderAndStart(std::move(loader), request_id, options, request,
                                std::move(client), annotation);
  }

 private:
  ~RequestBlockerFactory() override = default;

  void Disconnect() { DisconnectReceiversAndDestroy(); }

  mojo::Remote<network::mojom::URLLoaderFactory> next_;
  const url::Origin initiator_;
  const url::Origin top_frame_;
  const bool off_the_record_;
  const bool subframe_navigation_;
  const base::WeakPtr<BlockingReload> bypass_;
};

}  // namespace

void AddNavigationProtection(content::NavigationThrottleRegistry& registry) {
  if (registry.GetNavigationHandle().IsInMainFrame()) {
    registry.AddThrottle(std::make_unique<HarmfulSiteThrottle>(registry));
  }
}

bool IsNavigationProtectionEnabled() {
  return GetState().navigation_protection_enabled;
}

bool ShouldBlockScriptPopup(content::WebContents& contents,
                            const GURL& top_level_url,
                            const GURL& opener_url,
                            const GURL& target_url,
                            bool off_the_record) {
  const State& state = GetState();
  if (!state.navigation_protection_enabled ||
      (state.rules.popups.empty() && !state.rules.popup_destinations) ||
      !top_level_url.SchemeIsHTTPOrHTTPS()) {
    return false;
  }
  const auto* bypass = BlockingReload::FromWebContents(&contents);
  if (bypass && bypass->IsCurrentDocument()) {
    return false;
  }
  const auto& options =
      off_the_record ? state.private_site_options : state.site_options;
  const auto entry = options.find(url::Origin::Create(top_level_url));
  if (entry != options.end() && !(entry->second & kAds)) {
    return false;
  }
  const auto& ads = state.rules.categories.front();
  if (ads && ads->matcher().ShouldDisableFilteringForDocument(
                 top_level_url, url::Origin::Create(top_level_url),
                 rules::ACTIVATION_TYPE_DOCUMENT)) {
    return false;
  }
  const GURL& source =
      opener_url.SchemeIsHTTPOrHTTPS() ? opener_url : top_level_url;
  const auto& targets = state.rules.popup_destinations;
  if (targets && target_url.SchemeIsHTTPOrHTTPS() &&
      targets->matcher().GetLoadPolicyForResourceLoad(
          target_url, filter::FirstPartyOrigin(url::Origin::Create(source)),
          rules::ELEMENT_TYPE_OTHER, false,
          nullptr) == filter::LoadPolicy::DISALLOW) {
    return true;
  }
  return MatchesPopupRules(top_level_url, state.rules.popups) ||
         (opener_url.host() != top_level_url.host() &&
          MatchesPopupRules(opener_url, state.rules.popups));
}

void AddRequestBlocker(network::URLLoaderFactoryBuilder& factory_builder,
                       const url::Origin& initiator,
                       const url::Origin& top_frame,
                       bool off_the_record,
                       bool is_subframe_navigation,
                       content::RenderFrameHost* frame,
                       int64_t page_id) {
  auto [receiver, next] = factory_builder.Append();
  base::MakeSelfDeleting<RequestBlockerFactory>(
      std::move(receiver), std::move(next), initiator, top_frame, off_the_record,
      is_subframe_navigation,
      BlockingReload::ForFactory(frame, page_id, is_subframe_navigation, top_frame));
}

static bool JNI_AeriAdBlockBridge_CanReloadWithoutBlocking(
    JNIEnv* env,
    const jni_zero::JavaRef<jobject>& java_contents) {
  return BlockingReload::CanStart(
      content::WebContents::FromJavaWebContents(java_contents));
}

static bool JNI_AeriAdBlockBridge_ReloadWithoutBlocking(
    JNIEnv* env,
    const jni_zero::JavaRef<jobject>& java_contents) {
  auto* contents = content::WebContents::FromJavaWebContents(java_contents);
  if (!BlockingReload::CanStart(contents)) {
    return false;
  }
  return BlockingReload::GetOrCreateForWebContents(contents)->Start();
}

static bool JNI_AeriAdBlockBridge_IsBlockingPaused(
    JNIEnv* env,
    const jni_zero::JavaRef<jobject>& java_contents) {
  auto* contents = content::WebContents::FromJavaWebContents(java_contents);
  auto* state = contents ? BlockingReload::FromWebContents(contents) : nullptr;
  return state && state->IsCurrentDocument();
}

static jni_zero::ScopedJavaLocalRef<jobjectArray>
JNI_AeriAdBlockBridge_GetAdSelectors(JNIEnv* env, const std::string& page_url) {
  const auto& rule_sets = GetState().rules;
  const auto& ads = rule_sets.categories.front();
  const GURL url(page_url);
  std::vector<std::string> selectors;
  if (ads && url.SchemeIsHTTPOrHTTPS()) {
    const auto origin = url::Origin::Create(url);
    const auto& matcher = ads->matcher();
    const auto& exceptions = rule_sets.cosmetic_exceptions;
    if (!matcher.ShouldDisableFilteringForDocument(
            url, origin, rules::ACTIVATION_TYPE_DOCUMENT) &&
        !(exceptions && exceptions->matcher().ShouldDisableFilteringForDocument(
                            url, origin, rules::ACTIVATION_TYPE_DOCUMENT))) {
      std::vector<std::string_view> matches;
      matcher.GetDomainSelectors(origin, matches);
      for (const auto& selector : matches) {
        if (selectors.size() == kMaxAdSelectors) {
          break;
        }
        selectors.emplace_back(selector);
      }
    }
  }
  return base::android::ToJavaArrayOfStrings(env, selectors);
}

static void JNI_AeriAdBlockBridge_Load(
    JNIEnv* env,
    const std::vector<std::string>& paths,
    const std::vector<int32_t>& categories,
    bool enabled,
    bool keep_previous,
    const jni_zero::JavaRef<jobject>& callback) {
  auto& state = GetState();
  state.navigation_protection_enabled = enabled;
  const uint64_t generation = ++state.generation;
  if (!keep_previous || paths.empty()) {
    state.rules = Rulesets();
  }
  if (paths.empty() || paths.size() != categories.size()) {
    base::android::RunIntCallbackAndroid(callback, 0);
    return;
  }
  base::ThreadPool::PostTaskAndReplyWithResult(
      FROM_HERE, {base::MayBlock(), base::TaskPriority::USER_VISIBLE},
      base::BindOnce(&IndexLists, paths, categories),
      base::BindOnce(
          [](uint64_t generation, jni_zero::ScopedJavaGlobalRef<jobject> callback,
             Rulesets rules) {
            auto& state = GetState();
            if (generation != state.generation) {
              return;
            }
            if (rules.count > 0) {
              state.rules = std::move(rules);
            }
            base::android::RunIntCallbackAndroid(callback, state.rules.count);
          },
          generation, jni_zero::ScopedJavaGlobalRef<jobject>(callback)));
}

static void JNI_AeriAdBlockBridge_SetSiteOptions(JNIEnv* env,
                                               const std::string& site,
                                               bool off_the_record,
                                               int32_t enabled) {
  const auto origin = url::Origin::Create(GURL(site));
  if (!origin.GetURL().SchemeIsHTTPOrHTTPS()) {
    return;
  }
  auto& state = GetState();
  auto& options = off_the_record ? state.private_site_options : state.site_options;
  if (enabled == kDefaultSiteOptions) {
    options.erase(origin);
  } else {
    options.insert_or_assign(origin, enabled);
  }
}

}  // namespace aeri

DEFINE_JNI(AeriAdBlockBridge)
