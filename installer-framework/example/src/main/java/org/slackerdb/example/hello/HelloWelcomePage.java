package org.slackerdb.example.hello;

import org.slackerdb.installer.WelcomePage;

/** 欢迎页：改欢迎语。文字用 msg(key, 参数...) 从消息文件读取。 */
public class HelloWelcomePage extends WelcomePage {

    @Override
    public void init() {
        setTitle(msg("hello.welcome.title", getProductName()));
        setMessage(msg("hello.welcome.message", getProductName(), getVersion()));
        enableFinish(false, false);   // 不显示“完成”按钮（这也是默认值，写出来只是演示）
    }

    @Override
    public boolean onNext() {
        return true;                  // 返回 false 会停在本页
    }
}
