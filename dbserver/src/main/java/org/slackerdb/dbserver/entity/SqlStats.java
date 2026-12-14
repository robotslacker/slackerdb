package org.slackerdb.dbserver.entity;

/**
 * 一条 SQL 的执行统计，取自 DuckDB 的查询级 profiling 指标（{@code sql_history_stats=ON} 时记录）。
 * 某项指标 DuckDB 没有给出时为 {@code null}。
 *
 * @param execTime         DuckDB 执行这条语句的耗时（秒），不含把结果发给客户端的时间
 * @param cpuTime          各线程耗时之和（秒，{@code query.cpu_time}）；不是操作系统统计的 CPU 时间
 * @param rowsScanned      扫描的行数（{@code query.total_rows_scanned}）
 * @param bytesScanned     扫描的数据量（{@code query.total_bytes_scanned}）
 * @param rowGroupsScanned 实际扫描的 row group 数（{@code query.total_row_groups_scanned}）
 * @param rowGroupsTotal   过滤裁剪前要扫描的 row group 数（{@code query.total_row_groups_to_scan}）
 * @param bytesRead        从文件读取的字节数，含 S3（{@code io.total_bytes_read}）
 * @param bytesWritten     写入文件的字节数，含 S3（{@code io.total_bytes_written}）
 * @param memoryAllocated  本条语句累计分配的内存（{@code system.total_memory_allocated}），是累计值而不是峰值
 * @param peakBufferMemory 执行期间<b>整个进程</b>缓冲区的峰值（{@code system.peak_buffer_memory}）；
 *                         有并发查询时包含它们占用的内存，不能当作本条语句的内存
 * @param bytesSpilled     溢出到临时目录的字节数（{@code system.total_bytes_spilled}）
 */
public record SqlStats(
        Double execTime,
        Double cpuTime,
        Long rowsScanned,
        Long bytesScanned,
        Long rowGroupsScanned,
        Long rowGroupsTotal,
        Long bytesRead,
        Long bytesWritten,
        Long memoryAllocated,
        Long peakBufferMemory,
        Long bytesSpilled
) {
}
