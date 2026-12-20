package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.server.ServiceInitEvent;
import com.vaadin.flow.server.VaadinServiceInitListener;
import org.springframework.stereotype.Component;

/**
 * 每个 UI 创建时就定下会话的语言。
 *
 * <p>{@link I18n#locale()} 先看浏览器的 {@code dbdesk.lang} cookie，只有在 HTTP 请求里才读得到。
 * 启动画面 2 秒后在定时线程里（{@code ui.access}）导航到 /main，主界面是在没有请求的线程上第一次取语言的，
 * 于是 cookie 被跳过、用了 profile 里存的语言，并记进会话——在这个浏览器里选过的语言，进主界面就变回去了。
 * UI 创建发生在页面请求里，在这里先取一次，会话里记下的就是 cookie 的语言。</p>
 */
@Component
public class LocaleInit implements VaadinServiceInitListener {

    @Override
    public void serviceInit(ServiceInitEvent event) {
        event.getSource().addUIInitListener(uiEvent -> I18n.locale());
    }
}
