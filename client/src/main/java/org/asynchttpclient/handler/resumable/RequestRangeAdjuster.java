/*
 *    Copyright (c) 2026 AsyncHttpClient Project. All rights reserved.
 *
 *    Licensed under the Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS,
 *    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *    See the License for the specific language governing permissions and
 *    limitations under the License.
 */
package org.asynchttpclient.handler.resumable;

import org.asynchttpclient.Request;
import org.jetbrains.annotations.ApiStatus;

/**
 * What the client needs of a {@link ResumableAsyncHandler}. An interface, because {@code ThrottleRequestFilter} wraps
 * the handler in a proxy, which keeps its interfaces but not its class.
 */
@ApiStatus.Internal
public interface RequestRangeAdjuster {

    /**
     * @param request the request about to be sent
     * @return the request with the Range header that resumes the download, or {@code request} itself
     */
    Request adjustRequestRange(Request request);
}
