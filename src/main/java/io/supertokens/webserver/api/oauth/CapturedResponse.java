/*
 *    Copyright (c) 2026, VRAI Labs and/or its affiliates. All rights reserved.
 *
 *    This software is licensed under the Apache License, Version 2.0 (the
 *    "License") as published by the Apache Software Foundation.
 *
 *    You may not use this file except in compliance with the License. You may
 *    obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 *    WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 *    License for the specific language governing permissions and limitations
 *    under the License.
 */

package io.supertokens.webserver.api.oauth;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A complete HTTP response (status, headers, body) held in memory, so one result can be written to several requests.
 * Used to share the result of a non-rotating OAuth refresh between identical requests in flight at the same time.
 */
final class CapturedResponse {

    private final int status;
    private final List<String[]> headers; // {name, value, "set" | "add"} in call order
    private final byte[] body;

    private CapturedResponse(int status, List<String[]> headers, byte[] body) {
        this.status = status;
        this.headers = Collections.unmodifiableList(headers);
        this.body = body;
    }

    void writeTo(HttpServletResponse resp) throws IOException {
        resp.setStatus(status);
        for (String[] header : headers) {
            if ("add".equals(header[2])) {
                resp.addHeader(header[0], header[1]);
            } else {
                resp.setHeader(header[0], header[1]);
            }
        }
        resp.getOutputStream().write(body);
    }

    /**
     * Records what a handler writes instead of sending it. Covers what the OAuth token handlers use: status, headers
     * and a body through the writer or the output stream. Nothing is committed to the wrapped response.
     */
    static final class Recorder extends HttpServletResponseWrapper {
        private int status = SC_OK;
        private final List<String[]> headers = new ArrayList<>();
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private PrintWriter writer;
        private ServletOutputStream outputStream;

        Recorder(HttpServletResponse resp) {
            super(resp);
        }

        CapturedResponse capture() {
            if (writer != null) {
                writer.flush();
            }
            return new CapturedResponse(status, new ArrayList<>(headers), body.toByteArray());
        }

        @Override
        public void setStatus(int sc) {
            this.status = sc;
        }

        @Override
        public int getStatus() {
            return status;
        }

        @Override
        public void setHeader(String name, String value) {
            headers.add(new String[]{name, value, "set"});
        }

        @Override
        public void addHeader(String name, String value) {
            headers.add(new String[]{name, value, "add"});
        }

        @Override
        public void setIntHeader(String name, int value) {
            setHeader(name, Integer.toString(value));
        }

        @Override
        public void addIntHeader(String name, int value) {
            addHeader(name, Integer.toString(value));
        }

        @Override
        public void setContentType(String type) {
            setHeader("Content-Type", type);
        }

        @Override
        public void sendError(int sc) {
            this.status = sc;
        }

        @Override
        public void sendError(int sc, String msg) {
            this.status = sc;
            body.writeBytes(String.valueOf(msg).getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public PrintWriter getWriter() {
            if (writer == null) {
                writer = new PrintWriter(new OutputStreamWriter(body, StandardCharsets.UTF_8));
            }
            return writer;
        }

        @Override
        public ServletOutputStream getOutputStream() {
            if (outputStream == null) {
                outputStream = new ServletOutputStream() {
                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setWriteListener(WriteListener writeListener) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public void write(int b) {
                        body.write(b);
                    }
                };
            }
            return outputStream;
        }

        @Override
        public void flushBuffer() {
            if (writer != null) {
                writer.flush();
            }
        }

        @Override
        public boolean isCommitted() {
            return false;
        }

        @Override
        public void resetBuffer() {
            if (writer != null) {
                writer.flush();
            }
            body.reset();
        }

        @Override
        public void reset() {
            resetBuffer();
            headers.clear();
            status = SC_OK;
        }
    }
}
