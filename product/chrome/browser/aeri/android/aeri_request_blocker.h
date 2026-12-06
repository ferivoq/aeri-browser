// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

#ifndef CHROME_BROWSER_AERI_ANDROID_AERI_REQUEST_BLOCKER_H_
#define CHROME_BROWSER_AERI_ANDROID_AERI_REQUEST_BLOCKER_H_

#include <cstdint>

namespace content {
class RenderFrameHost;
}
namespace network {
class URLLoaderFactoryBuilder;
}
namespace url {
class Origin;
}

namespace aeri {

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
