package org.slackerdb.dbdesk.web;

import org.slackerdb.dbdesk.access.sql.SqlAssist;
import org.slackerdb.dbdesk.access.sql.SqlAssistService;
import org.slackerdb.dbdesk.i18n.Localized;
import org.slackerdb.dbdesk.ui.I18n;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Locale;
import java.util.Map;

/**
 * SQL 控制台的补全与格式化接口（D7）。编辑器（{@code sql-editor.ts}）按键时直接调用，不经 Vaadin 往返
 * （按键级的请求走 Vaadin 会排在 UI 事件队列里，且会话锁会与执行中的查询互相等待）。
 *
 * <ul>
 *   <li>{@code POST /desk/sql/complete} {@code {key, text, cursor}} → {@code {from, to, source, options:[{label, type, detail}]}}；</li>
 *   <li>{@code POST /desk/sql/format} {@code {key, text}} → {@code {text}}；失败 422 {@code {error}}。</li>
 * </ul>
 *
 * <p>{@code key} 由控制台在打开时登记（{@link SqlAssistService#register}），对应当前连接；{@code lang} 决定错误文案语言。
 * 不做鉴权（内部工具）。</p>
 */
@RestController
@RequestMapping("/desk/sql")
public class DeskSqlController {

    public record CompleteRequest(String key, String text, int cursor) {
    }

    public record FormatRequest(String key, String text, String lang) {
    }

    @PostMapping("/complete")
    public ResponseEntity<Object> complete(@RequestBody CompleteRequest request) {
        try {
            SqlAssist.Completion completion = SqlAssistService.instance()
                    .complete(request.key(), request.text() == null ? "" : request.text(), request.cursor());
            return ResponseEntity.ok(completion);
        } catch (RuntimeException e) {
            // 补全失败不打扰用户：返回空候选，原因放在 error 里供排查
            return ResponseEntity.ok(Map.of("from", request.cursor(), "to", request.cursor(), "options", java.util.List.of(),
                    "source", "error", "error", String.valueOf(e.getMessage())));
        }
    }

    @PostMapping("/format")
    public ResponseEntity<Object> format(@RequestBody FormatRequest request) {
        try {
            return ResponseEntity.ok(Map.of("text",
                    SqlAssistService.instance().format(request.key(), request.text() == null ? "" : request.text())));
        } catch (RuntimeException e) {
            Locale locale = request.lang() == null || request.lang().isBlank() ? Locale.ENGLISH : Locale.forLanguageTag(request.lang());
            String message = e instanceof Localized localized
                    ? render(locale, localized) : String.valueOf(e.getMessage());
            return ResponseEntity.unprocessableContent().body(Map.of("error", message));
        }
    }

    private static String render(Locale locale, Localized localized) {
        String text = I18n.lookup(locale, localized.messageKey(), localized.messageArgs());
        return text == null ? localized.messageKey() : text;
    }
}
