// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

#include "chrome/browser/aeri/android/aeri_request_blocker.h"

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
#include "content/public/browser/reload_type.h"
#include "content/public/browser/render_frame_host.h"
#include "content/public/browser/web_contents.h"
#include "content/public/browser/web_contents_observer.h"
#include "content/public/browser/web_contents_user_data.h"
#include "mojo/public/cpp/bindings/remote.h"
#include "mojo/public/cpp/bindings/self_owned_receiver.h"
#include "net/base/net_errors.h"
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
using Destination = network::mojom::RequestDestination;

constexpr int kAds = 1;
constexpr int kTrackers = 2;
constexpr int kCookieNotices = 4;
constexpr int kHarmful = 8;
constexpr int kDefaultSiteOptions = kAds | kTrackers;
constexpr std::array<int, 4> kCategories = {kAds, kTrackers, kCookieNotices,
                                           kHarmful};
constexpr size_t kMaxListBytes = 20 * 1024 * 1024;

struct Ruleset {
  explicit Ruleset(base::span<const uint8_t> indexed)
      : bytes(indexed.begin(), indexed.end()), matcher(bytes) {}

  std::vector<uint8_t> bytes;
  filter::IndexedRulesetMatcher matcher;
};

struct Rulesets {
  std::array<std::unique_ptr<Ruleset>, kCategories.size()> categories;
  int count = 0;
};

Rulesets IndexLists(const std::vector<std::string>& paths,
                   const std::vector<int32_t>& categories) {
  filter::RuleParser parser;
  std::array<filter::RulesetIndexer, kCategories.size()> indexers = {
      filter::RulesetIndexer(0), filter::RulesetIndexer(0),
      filter::RulesetIndexer(0), filter::RulesetIndexer(0)};
  std::array<bool, kCategories.size()> indexed = {};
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
      if (parser.Parse(line) != rules::RULE_TYPE_URL) {
        continue;
      }
      const auto rule = parser.url_rule().ToProtobuf();
      bool added = false;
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
  return result;
}

// The factory, JNI entry point, and the indexing reply run on the browser UI
// sequence. The worker returns a complete replacement snapshot.
struct State {
  uint64_t generation = 0;
  Rulesets rules;
  base::flat_map<url::Origin, int> site_options;
  base::flat_map<url::Origin, int> private_site_options;
};

State& GetState() {
  static base::NoDestructor<State> state;
  return *state;
}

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
    const auto& matcher = ruleset->matcher;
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

static void JNI_AeriAdBlockBridge_Load(
    JNIEnv* env,
    const std::vector<std::string>& paths,
    const std::vector<int32_t>& categories,
    bool keep_previous,
    const jni_zero::JavaRef<jobject>& callback) {
  auto& state = GetState();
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
