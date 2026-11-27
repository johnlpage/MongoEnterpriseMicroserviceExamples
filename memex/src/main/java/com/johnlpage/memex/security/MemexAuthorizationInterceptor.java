package com.johnlpage.memex.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/** Enforces the demo bearer role and explicit controller read/write metadata. */
public class MemexAuthorizationInterceptor implements HandlerInterceptor {
  private final MemexSecurity security;

  public MemexAuthorizationInterceptor(MemexSecurity security) {
    this.security = security;
  }

  @Override
  public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
      throws Exception {
    String path = request.getServletPath();
    if (!security.isEnabled() || !isProtectedPath(path)) return true;

    MemexRole role = security.roleFor(request);
    if (role == null) {
      response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Bearer token must be reader or writer");
      return false;
    }

    MemexCallerContext context = new MemexCallerContext(role, request.getHeader(MemexSecurity.ACTING_USER_HEADER));
    request.setAttribute(MemexSecurity.CONTEXT_ATTRIBUTE, context);

    if (path.startsWith("/api/")) {
      MemexAccess access = handler instanceof HandlerMethod handlerMethod
          ? AnnotatedElementUtils.findMergedAnnotation(handlerMethod.getMethod(), MemexAccess.class)
          : null;
      if (access == null) {
        response.sendError(HttpServletResponse.SC_FORBIDDEN,
            "API operation has no access classification; no role is authorized");
        return false;
      }
      if (access.value() == MemexOperation.WRITE && role != MemexRole.READ_WRITE) {
        response.sendError(HttpServletResponse.SC_FORBIDDEN, "readOnly role cannot call write operations");
        return false;
      }
    }
    return true;
  }

  private boolean isProtectedPath(String path) {
    return path.startsWith("/api/") || path.equals("/mcp") || path.equals("/mcp/tools")
        || path.equals("/openapi.json");
  }
}
