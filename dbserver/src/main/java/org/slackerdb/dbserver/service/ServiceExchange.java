package org.slackerdb.dbserver.service;

import com.alibaba.fastjson2.JSONObject;
import io.javalin.http.Context;

import java.util.HashMap;
import java.util.Map;

/**
 * 一次数据服务调用的请求与响应：{@link APIService} 执行服务时只通过它读参数、写结果。
 *
 * <p>HTTP 路由用 {@link #http(Context)} 包一层 Javalin；MCP 用 {@link CapturedExchange} 在进程内调用，
 * 两条入口因此走同一段执行逻辑（参数替换、缓存、filter、并发闸门、超时），不必复制。
 * 方法名与 Javalin {@link Context} 的同名方法一致，执行代码几乎不用改。</p>
 */
interface ServiceExchange {

    /** 调用方传入的参数：GET 取查询串，POST 取 JSON 正文的顶层字段。 */
    Map<String, String> requestParameters(String serviceType);

    String header(String name);

    void attribute(String key, Object value);

    ServiceExchange status(int status);

    void json(Object body);

    ServiceExchange contentType(String contentType);

    void result(byte[] body);

    static ServiceExchange http(Context ctx) {
        return new ServiceExchange() {
            @Override
            public Map<String, String> requestParameters(String serviceType) {
                Map<String, String> parameters = new HashMap<>();
                if ("GET".equalsIgnoreCase(serviceType)) {
                    for (String key : ctx.queryParamMap().keySet()) {
                        parameters.put(key, ctx.queryParam(key));
                    }
                } else if ("POST".equalsIgnoreCase(serviceType)) {
                    String bodyText = ctx.body();
                    if (bodyText != null && !bodyText.isBlank()) {
                        JSONObject raw = JSONObject.parseObject(bodyText);
                        if (raw != null) {
                            for (String key : raw.keySet()) {
                                parameters.put(key, raw.getString(key));
                            }
                        }
                    }
                }
                return parameters;
            }

            @Override
            public String header(String name) {
                return ctx.header(name);
            }

            @Override
            public void attribute(String key, Object value) {
                ctx.attribute(key, value);
            }

            @Override
            public ServiceExchange status(int status) {
                ctx.status(status);
                return this;
            }

            @Override
            public void json(Object body) {
                ctx.json(body);
            }

            @Override
            public ServiceExchange contentType(String contentType) {
                ctx.contentType(contentType);
                return this;
            }

            @Override
            public void result(byte[] body) {
                ctx.result(body);
            }
        };
    }

    /** 进程内调用：参数与请求头由调用方给出，响应留在对象里。 */
    final class CapturedExchange implements ServiceExchange {
        private final Map<String, String> parameters;
        private final Map<String, String> headers;
        private final Map<String, Object> attributes = new HashMap<>();
        private int status = 200;
        private Object jsonBody;
        private byte[] rawBody;

        CapturedExchange(Map<String, String> parameters, Map<String, String> headers) {
            this.parameters = parameters;
            this.headers = headers;
        }

        @Override
        public Map<String, String> requestParameters(String serviceType) {
            return parameters;
        }

        @Override
        public String header(String name) {
            return headers.get(name);
        }

        @Override
        public void attribute(String key, Object value) {
            attributes.put(key, value);
        }

        @Override
        public ServiceExchange status(int status) {
            this.status = status;
            return this;
        }

        @Override
        public void json(Object body) {
            this.jsonBody = body;
        }

        @Override
        public ServiceExchange contentType(String contentType) {
            return this;
        }

        @Override
        public void result(byte[] body) {
            this.rawBody = body;
        }

        int status() {
            return status;
        }

        Object attribute(String key) {
            return attributes.get(key);
        }

        /** 响应正文：缓存路径写的是现成的 JSON 字节，其他路径写的是 Map。 */
        JSONObject body() {
            if (rawBody != null) {
                return JSONObject.parseObject(new String(rawBody, java.nio.charset.StandardCharsets.UTF_8));
            }
            return jsonBody == null ? new JSONObject() : JSONObject.from(jsonBody);
        }
    }
}
