package com.johnlpage.memex.config;

import com.johnlpage.memex.security.MemexAuthorizationInterceptor;
import com.johnlpage.memex.security.MemexSecurity;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class MemexSecurityWebConfig implements WebMvcConfigurer {
  private final MemexSecurity security;

  public MemexSecurityWebConfig(MemexSecurity security) {
    this.security = security;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(new MemexAuthorizationInterceptor(security));
  }
}
