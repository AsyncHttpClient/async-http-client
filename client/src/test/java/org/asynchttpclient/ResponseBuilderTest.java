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
package org.asynchttpclient;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.asynchttpclient.netty.EagerResponseBodyPart;
import org.asynchttpclient.netty.NettyResponseStatus;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ResponseBuilderTest {

    private static HttpResponseBodyPart part(String body) {
        return new EagerResponseBodyPart(Unpooled.wrappedBuffer(body.getBytes(StandardCharsets.UTF_8)), false);
    }

    private static Response.ResponseBuilder builderWithParts(String... parts) {
        Response.ResponseBuilder builder = new Response.ResponseBuilder();
        builder.accumulate(new NettyResponseStatus(null, null, null));
        for (String body : parts) {
            builder.accumulate(part(body));
        }
        return builder;
    }

    private static void assertBody(String expected, Response response) throws IOException {
        byte[] bytes = expected.getBytes(StandardCharsets.UTF_8);
        assertEquals(!expected.isEmpty(), response.hasResponseBody());
        assertEquals(expected, response.getResponseBody(StandardCharsets.UTF_8));
        assertEquals(expected, response.getResponseBody());
        assertArrayEquals(bytes, response.getResponseBodyAsBytes());
        assertArrayEquals(bytes, response.getResponseBodyAsBytesView());
        assertEquals(expected, StandardCharsets.UTF_8.decode(response.getResponseBodyAsByteBuffer()).toString());
        try (InputStream in = response.getResponseBodyAsStream()) {
            assertArrayEquals(bytes, in.readAllBytes());
        }
        ByteBuf buf = response.getResponseBodyAsByteBuf();
        try {
            assertEquals(expected, buf.toString(StandardCharsets.UTF_8));
        } finally {
            buf.release();
        }
    }

    private static void accumulateBody(Response.ResponseBuilder builder, String body) {
        builder.accumulate(new NettyResponseStatus(null, null, null));
        builder.accumulate(new EagerResponseBodyPart(Unpooled.wrappedBuffer(body.getBytes(StandardCharsets.UTF_8)), true));
    }

    @Test
    public void testAResponseKeepsItsBodyWhenTheBuilderIsReused() {
        // AsyncCompletionHandler resets its builder on every onStatusReceived, so a handler instance reused for
        // a second request refills the same list. A response holding that list would take on the second body.
        Response.ResponseBuilder builder = new Response.ResponseBuilder();
        accumulateBody(builder, "first");
        Response first = builder.build();

        builder.reset();
        accumulateBody(builder, "second");
        Response second = builder.build();

        assertEquals("first", first.getResponseBody(StandardCharsets.UTF_8));
        assertEquals("second", second.getResponseBody(StandardCharsets.UTF_8));
    }

    @Test
    public void testAResponseKeepsItsBodyWhenTheBuilderAccumulatesAgain() {
        // Without a reset in between, a further part must not appear in a response that was already built.
        Response.ResponseBuilder builder = new Response.ResponseBuilder();
        accumulateBody(builder, "first");
        Response first = builder.build();

        builder.accumulate(new EagerResponseBodyPart(Unpooled.wrappedBuffer(" second".getBytes(StandardCharsets.UTF_8)), true));

        assertEquals("first", first.getResponseBody(StandardCharsets.UTF_8));
        assertEquals("first second", builder.build().getResponseBody(StandardCharsets.UTF_8));
    }

    @Test
    public void testAResponseKeepsItsBodyWhenTheBuilderIsResetAndNotRebuilt() {
        Response.ResponseBuilder builder = new Response.ResponseBuilder();
        accumulateBody(builder, "first");
        Response first = builder.build();

        builder.reset();

        assertTrue(first.hasResponseBody());
        assertEquals("first", first.getResponseBody(StandardCharsets.UTF_8));
    }

    @Test
    public void testNoStatusBuildsNoResponse() {
        Response.ResponseBuilder builder = new Response.ResponseBuilder();
        builder.accumulate(part("body"));
        assertNull(builder.build());
    }

    @Test
    public void testNoBodyParts() throws IOException {
        assertBody("", builderWithParts().build());
    }

    @Test
    public void testOnlyEmptyBodyParts() throws IOException {
        assertBody("", builderWithParts("", "").build());
    }

    @Test
    public void testOneBodyPart() throws IOException {
        assertBody("one", builderWithParts("one").build());
    }

    @Test
    public void testEmptyPartsAroundOneBodyPart() throws IOException {
        HttpResponseBodyPart one = part("one");
        Response.ResponseBuilder builder = builderWithParts("");
        builder.accumulate(one);
        builder.accumulate(part(""));
        Response response = builder.build();

        assertBody("one", response);
        // The empty parts were dropped: a lone part's array is handed out as is.
        assertSame(one.getBodyPartBytes(), response.getResponseBodyAsBytesView());
    }

    @Test
    public void testSeveralBodyParts() throws IOException {
        assertBody("one two three", builderWithParts("one", " two", " three").build());
    }

    @Test
    public void testBuildingTwiceGivesTheSameBody() throws IOException {
        for (String[] parts : new String[][]{{}, {"one"}, {"one", " two", " three"}}) {
            Response.ResponseBuilder builder = builderWithParts(parts);
            Response first = builder.build();
            Response second = builder.build();
            String expected = String.join("", parts);
            assertBody(expected, first);
            assertBody(expected, second);
        }
    }

    @Test
    public void testAResponseWithoutABodyStaysEmptyWhenTheBuilderAccumulatesAgain() throws IOException {
        Response.ResponseBuilder builder = builderWithParts();
        Response first = builder.build();

        builder.accumulate(part("late"));

        assertBody("", first);
        assertBody("late", builder.build());
    }

    @Test
    public void testAResponseKeepsItsPartsWhenTheBuilderAccumulatesAfterSeveral() throws IOException {
        Response.ResponseBuilder builder = builderWithParts("one", " two");
        Response first = builder.build();

        builder.accumulate(part(" three"));

        assertBody("one two", first);
        assertBody("one two three", builder.build());
    }

    @Test
    public void testResetBetweenMultiPartResponses() throws IOException {
        Response.ResponseBuilder builder = builderWithParts("one", " two", " three");
        Response first = builder.build();

        builder.reset();
        assertNull(builder.build());
        builder.accumulate(new NettyResponseStatus(null, null, null));
        builder.accumulate(part("four"));
        Response second = builder.build();

        builder.reset();
        builder.accumulate(new NettyResponseStatus(null, null, null));
        builder.accumulate(part("five"));
        builder.accumulate(part(" six"));
        Response third = builder.build();

        builder.reset();
        builder.accumulate(new NettyResponseStatus(null, null, null));
        Response fourth = builder.build();

        assertBody("one two three", first);
        assertBody("four", second);
        assertBody("five six", third);
        assertBody("", fourth);
    }
}
