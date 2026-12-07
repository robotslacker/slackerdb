package org.slackerdb.dbinstall.checks;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.installer.Host;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.SystemCheck;

import java.util.function.Predicate;

/** 只在某些操作中执行的检查（例如磁盘、glibc 只在安装程序时检查）；其余操作直接通过。 */
public final class OpCheck extends SystemCheck {

    private final Predicate<Operation> when;
    private final SystemCheck delegate;

    public OpCheck(Predicate<Operation> when, SystemCheck delegate) {
        this.when = when;
        this.delegate = delegate;
        setId(delegate.getId());
        setDescription(delegate.getDescription());
        if (delegate.getHint() != null) {
            setHint(delegate.getHint());
        }
        setWarnOnly(delegate.isWarnOnly());
    }

    @Override
    public Result check(Host host) {
        if (!when.test(Operation.of(getString(Keys.OPERATION)))) {
            return Result.ok();
        }
        return delegate.check(host);
    }
}
