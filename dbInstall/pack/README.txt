SlackerDB 离线安装包 / SlackerDB offline installer
==================================================

Web 向导 / Web wizard:
    ./install.sh                     (Windows: install.bat)
    then open the URL it prints / 打开输出的地址

终端安装 / Unattended:
    ./install.sh -f samples/install-standalone.yaml
    ./install.sh -f my.yaml --dry-run      仅检查与预览 / check and preview only
    ./install.sh --print-sample > my.yaml  生成完整的示例 / full sample with every field
    删库、移除节点需要确认，终端执行时加 --yes / dropDatabase and removeNodes ask for confirmation: add --yes

同一个程序完成安装之后的管理操作，由响应文件的 operation 决定：
The same program manages the deployment afterwards; set "operation" in the response file:
    install | addNodes | removeNodes | createDatabase | dropDatabase | alterDatabase

管理操作请使用当初安装时的响应文件。增删节点后，安装器会在原文件旁写出 <原名>.new.yaml，之后请改用它。
Use the response file of the original installation for management operations. After adding or removing
nodes the installer writes <name>.new.yaml next to it: use that file from then on.

samples/ 中有各种操作的示例。The samples/ directory has an example for every operation.

退出码 / Exit codes: 0 成功 ok; 1 校验或检查失败，未做改动 invalid or checks failed, nothing changed;
2 执行失败，已回滚 failed and rolled back; 3 部分节点失败 some nodes failed.
