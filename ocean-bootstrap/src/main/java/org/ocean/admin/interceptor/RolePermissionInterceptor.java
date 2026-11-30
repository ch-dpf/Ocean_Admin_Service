package org.ocean.admin.interceptor;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.kernel.audit.CurrentOperator;
import org.ocean.admin.kernel.common.ResponseResult;
import org.ocean.admin.platform.identity.service.AuthSessionContractService;
import org.ocean.admin.platform.identity.service.UserRoleService;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

/**
 * 基于角色的平台与接口权限拦截器
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RolePermissionInterceptor implements HandlerInterceptor {

    private static final Set<String> PUBLIC_PATHS =
            Set.of(
                    "/api/auth/login",
                    "/api/auth/platform-login",
                    "/api/auth/validate-token",
                    "/api/auth/introspect");

    private final AuthSessionContractService authSessionContractService;
    private final UserRoleService userRoleService;
    private final ObjectMapper objectMapper;

    @Override
    public boolean preHandle(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull Object handler)
            throws Exception {
        String requestUri = request.getRequestURI();
        String path =
                requestUri == null ? "" : requestUri.substring(request.getContextPath().length());
        if (!path.startsWith("/api/")) {
            return true;
        }
        // 依据 MVC 匹配到的路由模板识别任务预览，覆盖清单、样式及每一张瓦片。
        String route =
                String.valueOf(
                        request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
        boolean privatePreview =
                path.startsWith("/api/gis/previews/")
                        || route.startsWith("/api/gis/task/{taskId}/preview")
                        || route.startsWith("/api/gis/task/{taskId}/vector/")
                        || route.equals("/api/gis/dataSet/{id}/clip-preview");
        boolean clipExport = route.equals("/api/gis/dataSet/{id}/clip-export");
        if (PUBLIC_PATHS.contains(path)
                || path.startsWith("/api/gis") && !privatePreview && !clipExport) {
            return true;
        }

        String authHeader = request.getHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            writeError(response, 401, "未授权，请先登录");
            return false;
        }

        String token = authHeader.substring(7);
        AuthSessionContractService.AuthenticatedSession session =
                authSessionContractService.authenticate(token);
        if (session == null) {
            writeError(response, 401, "登录会话已失效，请重新登录");
            return false;
        }
        Long userId = session.getUserId();
        request.setAttribute(
                CurrentOperator.REQUEST_ATTRIBUTE,
                new CurrentOperator(userId, session.getUsername()));

        List<String> roleCodes = userRoleService.getUserRoleCodes(userId);
        String roleType = userRoleService.resolveRoleType(roleCodes);
        String method = request.getMethod();
        boolean analystAdminApi = path.startsWith("/api/analyst-admin/");
        boolean assistantApi = path.startsWith("/api/assistant/");

        if (UserRoleService.ROLE_TYPE_NORMAL_USER.equals(roleType) && !assistantApi) {
            writeError(response, 403, "普通用户不可访问数据管理平台");
            return false;
        }

        if (!analystAdminApi
                && isAdminManagementPath(path)
                && !userRoleService.canAccessAdminManagement(roleType)) {
            writeError(response, 403, "当前角色无权限访问成员/日志管理接口");
            return false;
        }

        // 预览POST/DELETE只创建和释放本人临时读取会话，不改变业务数据。
        if (!analystAdminApi
                && !assistantApi
                && !privatePreview
                && UserRoleService.ROLE_TYPE_REVIEWER.equals(roleType)
                && !isReadMethod(method)) {
            writeError(response, 403, "审查员仅可查看数据，不可执行写操作");
            return false;
        }

        return true;
    }

    private boolean isAdminManagementPath(String path) {
        return path.startsWith("/api/member/") || path.startsWith("/api/log/");
    }

    private boolean isReadMethod(String method) {
        return "GET".equalsIgnoreCase(method)
                || "HEAD".equalsIgnoreCase(method)
                || "OPTIONS".equalsIgnoreCase(method);
    }

    private void writeError(HttpServletResponse response, int code, String message)
            throws IOException {
        response.setStatus(code);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter()
                .write(objectMapper.writeValueAsString(ResponseResult.error(code, message)));
    }
}
