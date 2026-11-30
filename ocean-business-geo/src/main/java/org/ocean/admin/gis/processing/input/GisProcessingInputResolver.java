package org.ocean.admin.gis.processing.input;

import org.ocean.admin.gis.entity.GisProcessingInput;
import org.ocean.admin.gis.processing.GisInputSourceType;
import org.ocean.admin.gis.processing.GisSubmitProcessingCommand;
import org.ocean.admin.gis.progress.ProgressStage;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

/** 将不同来源转换为统一、可持久化的处理输入。 */
public interface GisProcessingInputResolver {
    /**
     * 返回当前解析器处理的输入来源类型。
     *
     * @return 解析器支持的来源类型
     */
    GisInputSourceType type();

    /** 历史来源只提供执行期读取。 */
    default List<GisProcessingInput> prepare(
            GisSubmitProcessingCommand command, String taskNo, long tileSetId) {
        throw new IllegalStateException("该来源不支持创建处理任务: " + type());
    }

    /**
     * 解析已持久化的输入记录并返回执行时可访问的路径。
     *
     * @param inputs 已登记的任务输入记录
     * @return 本次执行可访问的输入路径
     */
    List<Path> resolveRuntime(List<GisProcessingInput> inputs);

    /** 运行期间持有规范化资源；普通上传和工作区入口继续直接使用原有路径。 */
    default RuntimeInputs openRuntime(
            List<GisProcessingInput> inputs,
            org.ocean.admin.gis.dto.GisProcessingParameters parameters,
            Runnable heartbeat,
            Consumer<ProgressStage> progress) {
        return new RuntimeInputs(resolveRuntime(inputs), null, null);
    }

    record RuntimeInputs(List<Path> paths, Runnable verify, Runnable cleanup)
            implements AutoCloseable {
        public RuntimeInputs {
            paths = List.copyOf(paths);
            verify = verify == null ? () -> {} : verify;
            cleanup = cleanup == null ? () -> {} : cleanup;
        }

        public void verifySources() {
            verify.run();
        }

        @Override
        public void close() {
            cleanup.run();
        }
    }
}
