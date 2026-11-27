package com.johnlpage.memex.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;

class MemexSecurityTest {
  @Test
  void fixedDemoTokensMapOneToOneToRoles() {
    MemexSecurity security = new MemexSecurity(true);

    assertEquals(MemexRole.READ_ONLY, security.roleForAuthorization("Bearer reader"));
    assertEquals(MemexRole.READ_WRITE, security.roleForAuthorization("Bearer writer"));
    assertNull(security.roleForAuthorization(null));
    assertNull(security.roleForAuthorization("Bearer other"));
    assertNull(security.roleForAuthorization("reader"));
  }

  @Test
  void disabledSecurityDoesNotRequireBearerAndProvidesOptionalActingUser() {
    MemexSecurity security = new MemexSecurity(false);
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.addHeader(MemexSecurity.ACTING_USER_HEADER, "john");

    assertEquals(MemexRole.READ_WRITE, security.roleFor(request));
    assertEquals("john", security.contextFor(request).actingUser());

    MockHttpServletRequest withoutActingUser = new MockHttpServletRequest();
    assertNull(security.contextFor(withoutActingUser).actingUser());
  }

  @Test
  void interceptorRejectsMissingTokenAndReaderCannotWrite() throws Exception {
    MemexAuthorizationInterceptor interceptor = new MemexAuthorizationInterceptor(new MemexSecurity(true));
    MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/things");
    request.setServletPath("/api/things");
    MockHttpServletResponse response = new MockHttpServletResponse();

    assertFalse(interceptor.preHandle(request, response, writeHandler()));
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.getStatus());

    request = new MockHttpServletRequest("POST", "/api/things");
    request.setServletPath("/api/things");
    request.addHeader("Authorization", "Bearer reader");
    response = new MockHttpServletResponse();
    assertFalse(interceptor.preHandle(request, response, writeHandler()));
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.getStatus());
  }

  @Test
  void writerCanWriteAndContextCarriesOptionalActingUser() throws Exception {
    MemexSecurity security = new MemexSecurity(true);
    MemexAuthorizationInterceptor interceptor = new MemexAuthorizationInterceptor(security);
    MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/things");
    request.setServletPath("/api/things");
    request.addHeader("Authorization", "Bearer writer");
    request.addHeader(MemexSecurity.ACTING_USER_HEADER, "john");
    MockHttpServletResponse response = new MockHttpServletResponse();

    assertTrue(interceptor.preHandle(request, response, writeHandler()));
    assertEquals(MemexRole.READ_WRITE, security.contextFor(request).role());
    assertEquals("john", security.contextFor(request).actingUser());
  }

  @Test
  void readerCanReadAndDisabledSecurityAllowsRequestsWithoutToken() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/things");
    request.setServletPath("/api/things");
    request.addHeader("Authorization", "Bearer reader");
    MockHttpServletResponse response = new MockHttpServletResponse();
    MemexAuthorizationInterceptor secured = new MemexAuthorizationInterceptor(new MemexSecurity(true));
    assertTrue(secured.preHandle(request, response, readHandler()));

    request = new MockHttpServletRequest("POST", "/api/things");
    request.setServletPath("/api/things");
    response = new MockHttpServletResponse();
    MemexAuthorizationInterceptor disabled = new MemexAuthorizationInterceptor(new MemexSecurity(false));
    assertTrue(disabled.preHandle(request, response, writeHandler()));
  }

  @Test
  void protectedMcpDiscoveryEndpointRejectsUnrecognizedToken() throws Exception {
    MemexAuthorizationInterceptor interceptor = new MemexAuthorizationInterceptor(new MemexSecurity(true));
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/mcp/tools");
    request.setServletPath("/mcp/tools");
    request.addHeader("Authorization", "Bearer unknown");
    MockHttpServletResponse response = new MockHttpServletResponse();

    assertFalse(interceptor.preHandle(request, response, new Object()));
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.getStatus());
  }

  @Test
  void missingAccessClassificationDeniesReaderAndWriterWhenSecurityIsEnabled() throws Exception {
    MemexAuthorizationInterceptor interceptor = new MemexAuthorizationInterceptor(new MemexSecurity(true));
    for (String token : new String[] {"Bearer reader", "Bearer writer"}) {
      MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/things/unclassified");
      request.setServletPath("/api/things/unclassified");
      request.addHeader("Authorization", token);
      MockHttpServletResponse response = new MockHttpServletResponse();

      assertFalse(interceptor.preHandle(request, response, unclassifiedHandler()));
      assertEquals(HttpServletResponse.SC_FORBIDDEN, response.getStatus());
    }
  }

  private HandlerMethod writeHandler() throws NoSuchMethodException {
    return new HandlerMethod(new Endpoint(), Endpoint.class.getMethod("write"));
  }

  private HandlerMethod readHandler() throws NoSuchMethodException {
    return new HandlerMethod(new Endpoint(), Endpoint.class.getMethod("read"));
  }

  private HandlerMethod unclassifiedHandler() throws NoSuchMethodException {
    return new HandlerMethod(new Endpoint(), Endpoint.class.getMethod("unclassified"));
  }

  static class Endpoint {
    @MemexAccess(MemexOperation.READ)
    public void read() {}

    @MemexAccess(MemexOperation.WRITE)
    public void write() {}

    public void unclassified() {}
  }
}
