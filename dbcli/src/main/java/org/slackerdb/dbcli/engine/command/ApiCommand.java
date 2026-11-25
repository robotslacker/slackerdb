package org.slackerdb.dbcli.engine.command;

import org.slackerdb.dbcli.api.ApiCancelledException;
import org.slackerdb.dbcli.api.ApiConnection;
import org.slackerdb.dbcli.api.ApiException;
import org.slackerdb.dbcli.api.ApiParseException;
import org.slackerdb.dbcli.api.ApiRequest;
import org.slackerdb.dbcli.api.ApiRequestParser;
import org.slackerdb.dbcli.api.ApiResponse;
import org.slackerdb.dbcli.api.ApiResult;

import org.slackerdb.dbcli.engine.ScriptContext;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code _API}：发一次 HTTP 请求，打印状态/响应体，并刷新 {@code API.*} 运行时变量。
 *
 */
public final class ApiCommand implements ScriptCommand {

    @Override
    public Set<String> names() {
        return Set.of("API");
    }

    @Override
    public void execute(CommandCall call, Map<String, Object> ir) {
        String arguments = ir.get("arguments") == null ? "" : String.valueOf(ir.get("arguments"));
        if (arguments.strip().regionMatches(true, 0, "USING ", 0, "USING ".length())) {
            String metadataError = autoLoadApi(call.context());
            if (metadataError != null) {
                call.reportError(metadataError);
                return;
            }
        }
        ApiRequest request;
        try {
            request = ApiRequestParser.parse(arguments, call.context().paths(),
                    call.context().currentScriptDirectory(),
                    call.context().variables()::lookup,
                    name -> resolveConnection(call, name));
        } catch (ApiParseException invalid) {
            call.reportError(invalid.getMessage());
            return;
        }

        ApiResponse response;
        try {
            response = call.context().apiClient().send(request, call.host()::stopRequested);
        } catch (ApiCancelledException ignored) {
            // 停止流程负责输出/退出；这里只把控制权交回去。
            call.host().checkStopRequested();
            call.reportError("API request cancelled.");
            return;
        } catch (ApiException failed) {
            response = ApiResponse.failure(failed.getMessage());
            apply(call, request, response);
            call.reportError("API request failed [" + request.method() + " " + request.uri()
                    + "]: " + failed.getMessage());
            return;
        } catch (RuntimeException unexpected) {
            String message = messageOf(unexpected);
            response = ApiResponse.failure(message);
            apply(call, request, response);
            call.reportError("API request failed [" + request.method() + " " + request.uri()
                    + "]: " + message);
            return;
        }

        ApiResult result = apply(call, request, response);
        if (result.ok()) {
            call.context().output().printStatus("HTTP " + response.status());
        } else {
            call.countFailure("HTTP " + response.status() + " (unexpected status).");
        }
        printBody(call, response.body());
    }

    /**
     * `_API USING` 首次使用时自动加载 REST metadata：按 WORK → 当前脚本目录 → HOME 依次找
     * `metadata/api`、`metadata/restconnection`；找到第一个就加载，两处都没有则静默跳过。
     */
    private static String autoLoadApi(ScriptContext context) {
        for (String candidate : List.of("metadata/api", "metadata/restconnection")) {
            Path path = context.paths().findPath(candidate, context.currentScriptDirectory());
            if (path == null) {
                continue;
            }
            Path key = path.toAbsolutePath().normalize();
            if (context.loadedApiDirectories().contains(key)) {
                return null;
            }
            ApiMetadataLoader.Loaded loaded;
            try {
                loaded = ApiMetadataLoader.load(path, context.apis());
            } catch (RuntimeException failed) {
                String message = failed.getMessage();
                return message == null || message.isBlank()
                        ? "Cannot load API metadata [" + path + "]." : message;
            }
            context.loadedApiDirectories().add(key);
            if (loaded.names().isEmpty()) {
                // 这个候选目录存在但没有 JSON：继续看下一个候选
                continue;
            }
            context.output().printStatus("Loaded " + loaded.names().size() + " API connection"
                    + (loaded.names().size() > 1 ? "s" : "") + " from [" + path + "]: "
                    + String.join(", ", loaded.names()) + ".");
            for (String ignored : loaded.ignored()) {
                context.output().printStatus("Ignored API metadata [" + ignored + "].");
            }
            return null;
        }
        return null;
    }

    /** `_API USING` 的元数据：base_url/认证头里的 `${...}` 在这里按当前变量解析。 */
    private static ApiConnection resolveConnection(CommandCall call, String name) {
        ApiConnection connection = call.context().apis().get(name);
        if (connection == null) {
            return null;
        }
        return new ApiConnection(
                connection.name(),
                call.context().variables().resolve(connection.baseUrl()),
                call.context().variables().resolve(connection.authHeaderName()),
                call.context().variables().resolve(connection.authHeaderValue()),
                call.context().variables().resolve(connection.authHeaderPrefix()));
    }

    private static ApiResult apply(CommandCall call, ApiRequest request, ApiResponse response) {
        ApiResult result = ApiResult.from(response, request);
        call.context().variables().setRuntimeVariables(result.variables());
        return result;
    }

    private static void printBody(CommandCall call, String body) {
        if (body == null || body.isEmpty()) {
            return;
        }
        String[] lines = body.split("\\R", -1);
        int end = lines.length;
        if (end > 0 && lines[end - 1].isEmpty()) {
            end--;
        }
        for (int index = 0; index < end; index++) {
            call.context().output().printData(lines[index]);
        }
    }

    private static String messageOf(Throwable failure) {
        String message = failure == null ? null : failure.getMessage();
        return message == null || message.isBlank()
                ? (failure == null ? "request failed" : failure.getClass().getSimpleName())
                : message;
    }
}
