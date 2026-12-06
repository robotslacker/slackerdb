package org.slackerdb.installer.framework.payload;

/**
 * tar 包中的一项。
 *
 * @param path      相对路径（无前导 {@code ./}，目录不带结尾 {@code /}）
 * @param size      文件字节数
 * @param directory 是否目录
 * @param symlink   是否符号链接
 * @param mode      权限位
 */
public record TarEntry(String path, long size, boolean directory, boolean symlink, int mode) {
}
