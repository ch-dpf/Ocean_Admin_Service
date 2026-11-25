package org.ocean.admin.gis.processing.input;

import lombok.RequiredArgsConstructor;
import org.ocean.admin.gis.entity.GisProcessingInput;
import org.ocean.admin.gis.processing.GisInputSourceType;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;

/** 读取已有任务保存的输入位置。 */
@Component
@RequiredArgsConstructor
public class WorkspaceInputResolver implements GisProcessingInputResolver {
    private final ControlledWorkspaceResolver workspaceResolver;

    @Override
    public GisInputSourceType type() {
        return GisInputSourceType.WORKSPACE;
    }

    @Override
    public List<Path> resolveRuntime(List<GisProcessingInput> inputs) {
        return inputs.stream()
                .map(input -> workspaceResolver.resolve(
                        input.getWorkspaceCode(), input.getRelativePath()))
                .toList();
    }
}
