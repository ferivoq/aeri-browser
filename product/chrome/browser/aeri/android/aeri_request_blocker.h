// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

#ifndef CHROME_BROWSER_AERI_ANDROID_AERI_REQUEST_BLOCKER_H_
#define CHROME_BROWSER_AERI_ANDROID_AERI_REQUEST_BLOCKER_H_

#include <cstdint>

class GURL;

namespace content {
class NavigationThrottleRegistry;
class RenderFrameHost;
class WebContents;
}
namespace network {
class URLLoaderFactoryBuilder;
}
namespace url {
class Origin;
}

namespace aeri {

// Checks main-document requests and redirect destinations.
void AddNavigationProtection(content::NavigationThrottleRegistry& registry);
bool IsNavigationProtectionEnabled();

// Applies supported site-scoped popup filters to script-created windows.
bool ShouldBlockScriptPopup(content::WebContents& contents,
                            const GURL& top_level_url,
                            const GURL& opener_url,
                            const GURL& target_url,
                            bool off_the_record);

// Invoked for web subresources and child-frame navigation factories only.
void AddRequestBlocker(network::URLLoaderFactoryBuilder& factory_builder,
                       const url::Origin& initiator,
                       const url::Origin& top_frame,
                       bool off_the_record,
                       bool is_subframe_navigation,
                       content::RenderFrameHost* frame,
                       int64_t page_id);

}  // namespace aeri

#endif  // CHROME_BROWSER_AERI_ANDROID_AERI_REQUEST_BLOCKER_H_
