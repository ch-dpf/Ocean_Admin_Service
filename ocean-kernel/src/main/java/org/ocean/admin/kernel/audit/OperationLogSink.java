package org.ocean.admin.kernel.audit;

/**
 * 操作日志输出端口。具体存储由上层模块实现。
 * 定义日志存储端口
 */
@FunctionalInterface
public interface OperationLogSink {

    /**
     * 将操作日志命令交给上层配置的输出实现。
     *
     * @param command 待写入的操作日志命令
     */
    void write(OperationLogCommand command);
}
