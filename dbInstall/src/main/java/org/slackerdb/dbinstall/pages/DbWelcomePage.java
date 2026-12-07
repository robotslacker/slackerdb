package org.slackerdb.dbinstall.pages;

import org.slackerdb.installer.WelcomePage;

public class DbWelcomePage extends WelcomePage {

    @Override
    public void init() {
        setMessage(msg("welcome.message", getVersion()));
    }
}
