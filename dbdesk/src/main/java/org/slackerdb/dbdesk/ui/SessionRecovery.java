package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.server.CustomizedSystemMessages;
import com.vaadin.flow.server.ServiceInitEvent;
import com.vaadin.flow.server.VaadinServiceInitListener;
import org.springframework.stereotype.Component;

/**
 * 会话失效（含 dbDesk 重启）后自动重载页面，而不是停在"会话已过期"提示上。
 *
 * <p>门户常年挂在大屏上，没人去点提示；关掉提示后 Vaadin 客户端会在发现会话失效时直接刷新页面。</p>
 *
 * <p>Vaadin 25 的默认值本来就是"不提示、直接刷新"（{@code SystemMessages.sessionExpiredNotificationEnabled = false}），
 * 这里显式写一遍是为了把门户依赖的行为钉死，防止以后有人改系统消息时顺手打开提示。
 * S0 实测：门户页打开时重启 dbDesk，服务恢复约 3 秒后页面自动重载并重新出图。</p>
 */
@Component
public class SessionRecovery implements VaadinServiceInitListener {

    @Override
    public void serviceInit(ServiceInitEvent event) {
        event.getSource().setSystemMessagesProvider(info -> {
            CustomizedSystemMessages messages = new CustomizedSystemMessages();
            messages.setSessionExpiredNotificationEnabled(false);
            return messages;
        });
    }
}
