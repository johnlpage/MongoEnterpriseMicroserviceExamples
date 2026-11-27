package com.johnlpage.memex.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Resolves the intentionally simple demo bearer tokens and request identity. */
@Component
public class MemexSecurity {
  public static final String ACTING_USER_HEADER = "X-Memex-Acting-User";
  public static final String CONTEXT_ATTRIBUTE = MemexCallerContext.class.getName();

  private final boolean enabled;

  public MemexSecurity(@Value("${memex.security.enabled:false}") boolean enabled) {
    this.enabled = enabled;
  }

  public boolean isEnabled() {
    return enabled;
  }

  public MemexRole roleForAuthorization(String authorization) {
    if (authorization == null || !authorization.startsWith("Bearer ")) return null;
    return switch (authorization.substring("Bearer ".length())) {
      case "reader" -> MemexRole.READ_ONLY;
      case "writer" -> MemexRole.READ_WRITE;
      default -> null;
    };
  }

  public MemexRole roleFor(HttpServletRequest request) {
    if (!enabled) return MemexRole.READ_WRITE;
    return roleForAuthorization(request.getHeader("Authorization"));
  }

  public boolean isProtectedCredential(String authorization) {
    return roleForAuthorization(authorization) != null;
  }

  public MemexCallerContext contextFor(HttpServletRequest request) {
    Object context = request.getAttribute(CONTEXT_ATTRIBUTE);
    if (context instanceof MemexCallerContext callerContext) return callerContext;
    return new MemexCallerContext(roleFor(request), request.getHeader(ACTING_USER_HEADER));
  }
}
