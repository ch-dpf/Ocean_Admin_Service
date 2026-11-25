package org.ocean.admin.gis.processing.input;

import lombok.RequiredArgsConstructor;
import org.ocean.admin.gis.entity.GisProcessingInput;
import org.ocean.admin.gis.processing.GisInputSourceType;
import org.ocean.admin.gis.util.FileUploadUtil;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;

/** 读取已有任务保存的输入位置。 */
@Component
@RequiredArgsConstructor
public class UploadedFileInputResolver implements GisProcessingInputResolver {
    private final FileUploadUtil fileUploadUtil;

    @Override
    public GisInputSourceType type() {
        return GisInputSourceType.UPLOAD;
    }

    @Override
    public List<Path> resolveRuntime(List<GisProcessingInput> inputs) {
        return inputs.stream()
                .map(input -> fileUploadUtil.resolveStoredPath(input.getStorageKey()))
                .toList();
    }
}
