// node:test 直接跑 TypeScript（node ≥ 23.6 自带类型擦除）。
// 生产代码按 Vite 习惯写无扩展名的相对 import，这里补上 ".ts" 让 node 能解析。
import { registerHooks } from 'node:module';
import { existsSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

registerHooks({
    resolve(specifier, context, next) {
        if ((specifier.startsWith('./') || specifier.startsWith('../'))
            && !/\.[cm]?[jt]s$/.test(specifier) && context.parentURL) {
            const url = new URL(specifier + '.ts', context.parentURL);
            if (existsSync(fileURLToPath(url))) {
                return next(url.href, context);
            }
        }
        return next(specifier, context);
    }
});
