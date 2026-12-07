// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

#include "chrome/browser/aeri/android/aeri_request_blocker.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <map>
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
#include "base/strings/string_number_conversions.h"
#include "base/strings/string_split.h"
#include "base/strings/string_util.h"
#include "base/task/thread_pool.h"
#include "components/subresource_filter/core/common/first_party_origin.h"
#include "components/subresource_filter/core/common/indexed_ruleset.h"
#include "components/subresource_filter/core/common/load_policy.h"
#include "components/subresource_filter/tools/rule_parser/rule_parser.h"
#include "components/url_pattern_index/proto/rules.pb.h"
#include "content/public/browser/document_user_data.h"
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
constexpr size_t kMaxEntityAdSelectors = 16384;
constexpr size_t kMaxGenericAdSelectors = 16384;
constexpr size_t kMaxGenericAdSelectorBytes = 256 * 1024;
constexpr size_t kMaxComplexGenericAdSelectors = 1024;
constexpr size_t kMaxProceduralAdRules = 32;
constexpr std::string_view kHideDeclaration = "{display:none!important}\n";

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

using AdSelectorsByScope =
    std::map<std::string, std::vector<std::string>, std::less<>>;

struct Rulesets {
  std::array<std::unique_ptr<Ruleset>, kCategories.size()> categories;
  std::unique_ptr<Ruleset> documents;
  std::unique_ptr<Ruleset> popup_destinations;
  std::unique_ptr<Ruleset> cosmetic_exceptions;
  std::unique_ptr<Ruleset> generic_cosmetic_exceptions;
  base::flat_set<std::string> generic_ad_selectors;
  AdSelectorsByScope entity_ad_selectors;
  AdSelectorsByScope ad_selector_exceptions;
  std::string generic_ad_css;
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
    } else if (name == "ghide") {
      replacement = "generichide";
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

bool IsAdSelector(std::string_view selector) {
  return !selector.empty() && selector.size() <= 400 &&
         !selector.starts_with('+') &&
         !selector.starts_with('@') && !selector.starts_with('^') &&
         !selector.contains("/*") &&
         selector.find_first_of("{};\\") == std::string::npos;
}

bool HasCssAnchor(std::string_view selector) {
  return selector.find_first_of(".#[") != std::string_view::npos;
}

bool IsSupportedGenericAdSelector(std::string_view selector) {
  return HasCssAnchor(selector) && !selector.contains(',') &&
         !selector.contains(":has(") && !selector.contains(":has-text(") &&
         !selector.contains(":upward(") && !selector.contains(":style(") &&
         IsAdSelector(selector);
}

bool IsSafeLayoutLength(std::string_view value) {
  auto unit = value.find_first_not_of("0123456789.+-");
  if (unit == 0) {
    return false;
  }
  auto suffix = unit == std::string_view::npos ? std::string_view()
                                              : value.substr(unit);
  if (!suffix.empty() && suffix != "px" && suffix != "%" && suffix != "em" &&
      suffix != "rem" && suffix != "vw" && suffix != "vh") {
    return false;
  }
  double number;
  return base::StringToDouble(value.substr(0, unit), &number) &&
         std::abs(number) <= 10000 && (!suffix.empty() || number == 0);
}

bool IsSafeAdDeclaration(std::string_view declaration) {
  auto pair = base::SplitStringOnce(declaration, ':');
  if (!pair) {
    return false;
  }
  const auto property = base::TrimWhitespaceASCII(pair->first, base::TRIM_ALL);
  auto value = base::TrimWhitespaceASCII(pair->second, base::TRIM_ALL);
  if (value.ends_with("!important")) {
    value.remove_suffix(sizeof("!important") - 1);
    value = base::TrimWhitespaceASCII(value, base::TRIM_TRAILING);
  }
  if (property == "display") {
    return value == "none";
  }
  if (property == "visibility") {
    return value == "hidden" || value == "collapse";
  }
  if (property == "overflow" || property == "overflow-x" ||
      property == "overflow-y") {
    return value == "auto" || value == "hidden" || value == "visible" ||
           value == "scroll" || value == "clip";
  }
  constexpr auto kLayoutProperties = std::to_array<std::string_view>({
      "top", "right", "bottom", "left", "height", "width", "min-height",
      "min-width", "max-height", "max-width", "padding", "padding-top",
      "padding-right", "padding-bottom", "padding-left", "padding-block",
      "padding-block-start", "padding-block-end", "padding-inline",
      "padding-inline-start", "padding-inline-end", "margin", "margin-top",
      "margin-right", "margin-bottom", "margin-left", "margin-block",
      "margin-block-start", "margin-block-end", "margin-inline",
      "margin-inline-start", "margin-inline-end",
  });
  if (!std::ranges::contains(kLayoutProperties, property)) {
    return false;
  }
  if (value == "auto" || value == "none" || value == "initial" ||
      value == "unset") {
    return true;
  }
  auto values = base::SplitStringPiece(value, " \t", base::TRIM_WHITESPACE,
                                      base::SPLIT_WANT_NONEMPTY);
  return !values.empty() && values.size() <= 4 &&
         std::ranges::all_of(values, IsSafeLayoutLength);
}

std::optional<std::pair<std::string_view, std::string_view>> SplitAdOperator(
    std::string_view filter,
    std::string_view marker) {
  const size_t start = filter.rfind(marker);
  if (start == std::string_view::npos) {
    return std::nullopt;
  }
  return std::pair(filter.substr(0, start), filter.substr(start + marker.size()));
}

std::optional<std::pair<std::string_view, std::string_view>> ReadAdStyleAction(
    std::string_view filter) {
  const auto pair = SplitAdOperator(filter, ":style(");
  if (!pair || !pair->second.ends_with(')') || !IsAdSelector(pair->first)) {
    return std::nullopt;
  }
  const auto declarations = pair->second.substr(0, pair->second.size() - 1);
  const auto parts = base::SplitStringPiece(
      declarations, ";", base::TRIM_WHITESPACE, base::SPLIT_WANT_NONEMPTY);
  if (parts.empty() || parts.size() > 8 ||
      !std::ranges::all_of(parts, IsSafeAdDeclaration)) {
    return std::nullopt;
  }
  return std::pair(pair->first, declarations);
}

struct ProceduralAdRule {
  std::string_view subject;
  std::string_view text;
  std::string_view ancestor;
};

std::optional<ProceduralAdRule> ReadProceduralAdRule(std::string_view filter) {
  ProceduralAdRule result;
  if (const auto upward = SplitAdOperator(filter, ":upward(")) {
    auto ancestor = upward->second;
    if (!ancestor.ends_with(')')) {
      return std::nullopt;
    }
    ancestor.remove_suffix(1);
    ancestor = base::TrimWhitespaceASCII(ancestor, base::TRIM_ALL);
    if (!IsAdSelector(ancestor) || ancestor.contains('(') ||
        ancestor.contains(')') || ancestor.starts_with('*')) {
      return std::nullopt;
    }
    if (base::IsAsciiDigit(ancestor.front()) &&
        (ancestor.size() != 1 || ancestor.front() < '1' ||
         ancestor.front() > '4')) {
      return std::nullopt;
    }
    result.ancestor = ancestor;
    filter = upward->first;
  }
  if (const auto matching = SplitAdOperator(filter, ":has-text(")) {
    auto needle = matching->second;
    if (!needle.ends_with(')')) {
      return std::nullopt;
    }
    needle.remove_suffix(1);
    needle = base::TrimWhitespaceASCII(needle, base::TRIM_ALL);
    // Support literal needles only. Regex and additional procedural
    // operators require their own parser and execution budget.
    if (needle.empty() || needle.starts_with('/') ||
        needle.find_first_of("()\\") != std::string_view::npos) {
      return std::nullopt;
    }
    if (needle.starts_with('"') || needle.starts_with('\'')) {
      if (needle.size() < 3 || needle.back() != needle.front()) {
        return std::nullopt;
      }
      needle = needle.substr(1, needle.size() - 2);
    }
    if (needle.size() > 128) {
      return std::nullopt;
    }
    result.text = needle;
    filter = matching->first;
  }
  if ((result.text.empty() && result.ancestor.empty()) ||
      !IsAdSelector(filter) || !HasCssAnchor(filter) || filter.contains(',') ||
      filter.contains(":has(") || filter.contains(":upward(") ||
      filter.contains(":has-text(")) {
    return std::nullopt;
  }
  result.subject = filter;
  return result;
}

bool IsSupportedAdFilter(std::string_view selector, bool has_scope) {
  if (selector.contains(":style(")) {
    return has_scope && ReadAdStyleAction(selector).has_value();
  }
  if (selector.contains(":has-text(") || selector.contains(":upward(")) {
    return has_scope && ReadProceduralAdRule(selector).has_value();
  }
  return IsAdSelector(selector);
}

bool IsAdEntityScope(std::string_view scope) {
  if (!scope.ends_with(".*")) {
    return false;
  }
  scope.remove_suffix(2);
  return !scope.empty() && !scope.starts_with('.') && !scope.ends_with('.') &&
         !scope.contains("..") && std::ranges::all_of(scope, [](char c) {
           return base::IsAsciiAlphaNumeric(c) || c == '-' || c == '.';
         });
}

// Valid exact class and ID selectors can share a selector list.
bool IsSimpleAdSelector(std::string_view selector) {
  if ((!selector.starts_with('.') && !selector.starts_with('#')) ||
      selector.size() < 2) {
    return false;
  }
  auto name = selector.substr(1);
  if (name.starts_with('-')) {
    name.remove_prefix(1);
  }
  return !name.empty() && !base::IsAsciiDigit(name.front()) &&
         std::ranges::all_of(name, [](char c) {
           return base::IsAsciiAlphaNumeric(c) || c == '_' || c == '-';
         });
}

void AppendGenericAdCss(const base::flat_set<std::string>& selectors,
                        const base::flat_set<std::string_view>& exceptions,
                        std::string& css) {
  size_t group_size = 0;
  for (const auto& selector : selectors) {
    if (exceptions.contains(selector)) {
      continue;
    }
    if (!IsSimpleAdSelector(selector)) {
      // Parse compound selectors as independent CSS rules so one invalid rule
      // cannot discard a group of valid selectors.
      if (group_size > 0) {
        css.append(kHideDeclaration);
        group_size = 0;
      }
      css.append(selector).append(kHideDeclaration);
      continue;
    }
    if (group_size > 0) {
      css.push_back(',');
    }
    css.append(selector);
    if (++group_size == 64) {
      css.append(kHideDeclaration);
      group_size = 0;
    }
  }
  if (group_size > 0) {
    css.append(kHideDeclaration);
  }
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
  filter::RulesetIndexer generic_cosmetic_exceptions(0);
  bool indexed_generic_cosmetic_exceptions = false;
  std::vector<std::string> generic_ad_selectors;
  size_t generic_selector_bytes = 0;
  size_t complex_generic_count = 0;
  size_t entity_selector_count = 0;
  std::vector<std::string> document_rules;
  base::flat_set<std::string> disabled_document_rules;
  Rulesets result;
  struct ListCondition {
    bool parent_active;
    std::optional<bool> matches_mobile;
    bool saw_else = false;
  };
  for (size_t file = 0; file < paths.size(); ++file) {
    const auto& path = paths[file];
    std::string contents;
    if (!base::ReadFileToStringWithMaxSize(base::FilePath(path), &contents,
                                          kMaxListBytes)) {
      continue;
    }
    std::vector<ListCondition> conditions;
    bool cosmetics_active = true;
    for (auto line : base::SplitStringPiece(contents, "\n", base::TRIM_WHITESPACE,
                                           base::SPLIT_WANT_NONEMPTY)) {
      if (line.starts_with("!#if ")) {
        const auto condition =
            base::TrimWhitespaceASCII(line.substr(5), base::TRIM_ALL);
        std::optional<bool> matches;
        if (condition == "env_mobile" || condition == "!env_mobile") {
          matches = condition == "env_mobile";
        }
        conditions.push_back({cosmetics_active, matches});
        cosmetics_active &= matches.value_or(false);
        continue;
      }
      if (line == "!#else" && !conditions.empty()) {
        auto& current = conditions.back();
        cosmetics_active = current.parent_active && !current.saw_else &&
                           !current.matches_mobile.value_or(true);
        current.saw_else = true;
        continue;
      }
      if (line == "!#endif" && !conditions.empty()) {
        cosmetics_active = conditions.back().parent_active;
        conditions.pop_back();
        continue;
      }
      if (!cosmetics_active || line.starts_with('!') ||
          (line.starts_with('#') && !line.starts_with("##") &&
           !line.starts_with("#@#")) ||
          line.starts_with('[') || line.size() > 4096) {
        continue;
      }

      // Recognized mobile branches apply only to cosmetic rules.
      const bool unconditional = conditions.empty();
      if (unconditional && (categories[file] & kAds)) {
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
      if (unconditional && (categories[file] & kHarmful)) {
        if (auto document = ReadDocumentRule(line)) {
          if (document->disabled) {
            disabled_document_rules.insert(std::move(document->pattern));
          } else {
            document_rules.push_back(std::move(document->pattern));
          }
        }
      }
      std::string extended_style;
      const auto marker = line.find('#');
      if (marker != std::string_view::npos) {
        const auto suffix = line.substr(marker);
        const bool extended_exception = suffix.starts_with("#@?#");
        if (extended_exception || suffix.starts_with("#?#")) {
          // Chromium's parser recognizes the standard hide and exception
          // markers. The procedural expression still has to pass our grammar.
          extended_style = line;
          extended_style.erase(marker + (extended_exception ? 2 : 1), 1);
          line = extended_style;
        }
      }
      const auto type = parser.Parse(line);
      if (type == rules::RULE_TYPE_STYLE) {
        const auto& style = parser.style_rule();
        if (!(categories[file] & kAds) ||
            !IsSupportedAdFilter(style.selector, !style.domains.empty()) ||
            !std::ranges::all_of(style.domains, [](std::string_view scope) {
              return IsLiteralDomain(scope) || IsAdEntityScope(scope);
            })) {
          continue;
        }
        if (style.domains.empty()) {
          const bool simple = IsSimpleAdSelector(style.selector);
          if (style.is_allowlist) {
            result.ad_selector_exceptions[""].push_back(style.selector);
          } else if (IsSupportedGenericAdSelector(style.selector) &&
                     (simple ||
                      complex_generic_count < kMaxComplexGenericAdSelectors) &&
                     generic_ad_selectors.size() < kMaxGenericAdSelectors &&
                     generic_selector_bytes + style.selector.size() + 1 <=
                         kMaxGenericAdSelectorBytes) {
            generic_ad_selectors.push_back(style.selector);
            generic_selector_bytes += style.selector.size() + 1;
            complex_generic_count += !simple;
            ++result.count;
          }
          continue;
        }

        auto host_rule = style.ToProtobuf();
        host_rule.clear_domains();
        bool indexed_entity = false;
        for (const auto& domain : style.domains) {
          auto scope = base::ToLowerASCII(domain);
          if (style.is_allowlist) {
            result.ad_selector_exceptions[scope].push_back(style.selector);
          }
          if (!IsAdEntityScope(scope)) {
            host_rule.add_domains()->set_domain(std::move(scope));
          } else if (!style.is_allowlist &&
                     entity_selector_count < kMaxEntityAdSelectors) {
            result.entity_ad_selectors[scope].push_back(style.selector);
            ++entity_selector_count;
            indexed_entity = true;
          }
        }
        const bool indexed_host = !host_rule.domains().empty() &&
            indexers.front().AddStyleRuleFromProto(host_rule);
        if (indexed_host) {
          indexed.front() = true;
        }
        if (indexed_host || indexed_entity || style.is_allowlist) {
          ++result.count;
        }
        continue;
      }
      if (!unconditional) {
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
      constexpr int kCosmeticTypes = rules::ACTIVATION_TYPE_ELEMHIDE |
                                     rules::ACTIVATION_TYPE_GENERICHIDE;
      const auto cosmetic_types = rule.activation_types() & kCosmeticTypes;
      if ((categories[file] & kAds) && cosmetic_types) {
        auto exception = rule;
        // Chromium has no cosmetic activation types in its URL index. Use
        // independent document indexes to keep these rules out of request matching.
        exception.set_activation_types(rules::ACTIVATION_TYPE_DOCUMENT);
        exception.set_element_types(rules::ELEMENT_TYPE_UNSPECIFIED);
        if (cosmetic_types & rules::ACTIVATION_TYPE_ELEMHIDE) {
          added = cosmetic_exceptions.AddUrlRule(exception);
          indexed_cosmetic_exceptions |= added;
        }
        if (cosmetic_types & rules::ACTIVATION_TYPE_GENERICHIDE) {
          const bool indexed_generic =
              generic_cosmetic_exceptions.AddUrlRule(exception);
          indexed_generic_cosmetic_exceptions |= indexed_generic;
          added |= indexed_generic;
        }
        rule.set_activation_types(rule.activation_types() & ~kCosmeticTypes);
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
  if (indexed_generic_cosmetic_exceptions) {
    generic_cosmetic_exceptions.Finish();
    result.generic_cosmetic_exceptions =
        std::make_unique<Ruleset>(generic_cosmetic_exceptions.data());
  }
  result.generic_ad_selectors =
      base::flat_set<std::string>(std::move(generic_ad_selectors));
  std::vector<std::string_view> global_exceptions;
  if (auto entry = result.ad_selector_exceptions.find("");
      entry != result.ad_selector_exceptions.end()) {
    global_exceptions.assign(entry->second.begin(), entry->second.end());
  }
  AppendGenericAdCss(
      result.generic_ad_selectors,
      base::flat_set<std::string_view>(std::move(global_exceptions)),
      result.generic_ad_css);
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
  uint64_t cosmetic_revision = 0;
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

namespace {

bool DisablesCosmeticFiltering(const Ruleset* exceptions,
                              const GURL& url,
                              const url::Origin& origin) {
  return exceptions && exceptions->matcher().ShouldDisableFilteringForDocument(
                           url, origin, rules::ACTIVATION_TYPE_DOCUMENT);
}

std::string AdEntity(const GURL& url) {
  const auto registry = domains::GetRegistry(
      url, domains::EXCLUDE_UNKNOWN_REGISTRIES,
      domains::INCLUDE_PRIVATE_REGISTRIES);
  if (!registry || registry->empty()) {
    return {};
  }
  // Only the registrable label and its subdomains can match. For example,
  // shop.example.co.uk becomes shop.example.*, while example.other.co.uk
  // becomes example.other.* and cannot match example.*.
  std::string entity(url.host().substr(0, url.host().size() - registry->size()));
  entity.push_back('*');
  return entity;
}

void AppendScopedAdSelectors(const AdSelectorsByScope& index,
                             std::string_view scope,
                             std::vector<std::string_view>& selectors) {
  while (!scope.empty()) {
    if (const auto match = index.find(scope); match != index.end()) {
      selectors.insert(selectors.end(), match->second.begin(),
                       match->second.end());
    }
    const size_t dot = scope.find('.');
    if (dot == std::string_view::npos) {
      break;
    }
    scope.remove_prefix(dot + 1);
  }
}

// The first entry is the stylesheet. Each remaining group of three is a
// structured procedural rule (selector, literal text, optional ancestor).
std::vector<std::string> BuildAdCosmeticUpdate(const Rulesets& rule_sets,
                                              const GURL& url) {
  const auto& ads = rule_sets.categories.front();
  const auto origin = url::Origin::Create(url);
  if (DisablesCosmeticFiltering(ads.get(), url, origin) ||
      DisablesCosmeticFiltering(rule_sets.cosmetic_exceptions.get(), url,
                                 origin)) {
    return {""};
  }

  const auto& exceptions = rule_sets.ad_selector_exceptions;
  std::vector<std::string_view> allowed;
  if (auto global = exceptions.find(""); global != exceptions.end()) {
    allowed.assign(global->second.begin(), global->second.end());
  }
  const auto global_count = static_cast<std::ptrdiff_t>(allowed.size());
  const std::string entity = AdEntity(url);
  AppendScopedAdSelectors(exceptions, url.host(), allowed);
  AppendScopedAdSelectors(exceptions, entity, allowed);
  const bool has_generic_exceptions = std::any_of(
      allowed.begin() + global_count, allowed.end(),
      IsSupportedGenericAdSelector);
  const base::flat_set<std::string_view> excluded(std::move(allowed));

  std::string css;
  if (!DisablesCosmeticFiltering(rule_sets.generic_cosmetic_exceptions.get(),
                                  url, origin)) {
    if (has_generic_exceptions) {
      css.reserve(rule_sets.generic_ad_css.size());
      AppendGenericAdCss(rule_sets.generic_ad_selectors, excluded, css);
    } else {
      css = rule_sets.generic_ad_css;
    }
  }
  std::vector<std::string_view> matches;
  if (ads) {
    ads->matcher().GetDomainSelectors(origin, matches);
  }
  AppendScopedAdSelectors(rule_sets.entity_ad_selectors, entity, matches);
  std::vector<std::string> update(1);
  size_t count = 0;
  for (auto selector : matches) {
    if (excluded.contains(selector)) {
      continue;
    }
    if (const auto procedural = ReadProceduralAdRule(selector)) {
      if (update.size() < 1 + 3 * kMaxProceduralAdRules) {
        update.emplace_back(procedural->subject);
        update.emplace_back(procedural->text);
        update.emplace_back(procedural->ancestor);
      }
    } else if (const auto action = ReadAdStyleAction(selector)) {
      css.append(action->first).append("{").append(action->second).append("}\n");
    } else {
      css.append(selector).append(kHideDeclaration);
    }
    if (++count == kMaxAdSelectors) {
      break;
    }
  }
  update.front() = std::move(css);
  return update;
}

class DocumentAdStyles : public content::DocumentUserData<DocumentAdStyles> {
 public:
  GURL url;
  uint64_t revision = 0;
  bool enabled = false;
  bool has_styles = false;

 private:
  friend class content::DocumentUserData<DocumentAdStyles>;
  explicit DocumentAdStyles(content::RenderFrameHost* frame)
      : DocumentUserData(frame) {}
  DOCUMENT_USER_DATA_KEY_DECL();
};

DOCUMENT_USER_DATA_KEY_IMPL(DocumentAdStyles);

}  // namespace

static jni_zero::ScopedJavaLocalRef<jobjectArray>
JNI_AeriAdBlockBridge_TakeAdCosmeticUpdate(
    JNIEnv* env,
    const jni_zero::JavaRef<jobject>& java_contents,
    const std::string& page_url,
    bool enabled) {
  auto* contents = content::WebContents::FromJavaWebContents(java_contents);
  const GURL url = GURL(page_url).GetWithoutRef();
  if (!contents || !url.SchemeIsHTTPOrHTTPS()) {
    return {};
  }
  auto* frame = contents->GetPrimaryMainFrame();
  if (!frame->IsRenderFrameLive() ||
      frame->GetLastCommittedURL().GetWithoutRef() != url) {
    return {};
  }
  auto& previous = *DocumentAdStyles::GetOrCreateForCurrentDocument(frame);
  const auto& state = GetState();
  if (previous.url == url && previous.revision == state.cosmetic_revision &&
      previous.enabled == enabled) {
    return {};
  }
  previous.url = url;
  previous.revision = state.cosmetic_revision;
  previous.enabled = enabled;

  auto update = enabled ? BuildAdCosmeticUpdate(state.rules, url)
                        : std::vector<std::string>{""};
  const bool has_styles = update.size() > 1 || !update.front().empty();
  if (!has_styles && !previous.has_styles) {
    return {};
  }
  previous.has_styles = has_styles;
  return base::android::ToJavaArrayOfStrings(env, update);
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
    ++state.cosmetic_revision;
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
              ++state.cosmetic_revision;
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
