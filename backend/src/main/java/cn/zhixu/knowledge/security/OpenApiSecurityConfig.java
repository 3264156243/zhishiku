package cn.zhixu.knowledge.security;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.integration.ApiCredentialService;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.authentication.session.NullAuthenticatedSessionStrategy;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
public class OpenApiSecurityConfig {
  public static String code(int status) {
    return switch (status) {
      case 400 -> "INVALID_REQUEST";
      case 401 -> "INVALID_CREDENTIAL";
      case 403 -> "INSUFFICIENT_SCOPE";
      case 404 -> "RESOURCE_NOT_FOUND";
      case 405 -> "METHOD_NOT_ALLOWED";
      case 409 -> "CONFLICT";
      case 413 -> "PAYLOAD_TOO_LARGE";
      case 415 -> "UNSUPPORTED_MEDIA_TYPE";
      case 429 -> "RATE_LIMITED";
      case 502 -> "MODEL_CALL_FAILED";
      case 504 -> "MODEL_CALL_TIMEOUT";
      default -> "SERVICE_UNAVAILABLE";
    };
  }

  private static void error(HttpServletResponse response, int status, String message)
      throws IOException {
    response.setStatus(status);
    response.setContentType("application/json;charset=UTF-8");
    response.setHeader("Cache-Control", "no-store");
    if (status == 429) response.setHeader("Retry-After", "60");
    response
        .getWriter()
        .write(
            "{\"apiVersion\":\"v1\",\"code\":\""
                + code(status)
                + "\",\"message\":\""
                + message
                + "\"}");
  }

  @Bean
  @Order(1)
  SecurityFilterChain openApiSecurity(HttpSecurity http, ApiCredentialService credentials)
      throws Exception {
    http.securityMatcher("/api/open/**")
        .securityContext(s -> s.securityContextRepository(new NullSecurityContextRepository()))
        .sessionManagement(
            s ->
                s.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                    .sessionAuthenticationStrategy(new NullAuthenticatedSessionStrategy()))
        .requestCache(c -> c.disable())
        .csrf(c -> c.disable())
        .logout(c -> c.disable())
        .authorizeHttpRequests(a -> a.anyRequest().authenticated())
        .exceptionHandling(
            e ->
                e.authenticationEntryPoint((q, s, x) -> error(s, 401, "请提供有效API凭据"))
                    .accessDeniedHandler((q, s, x) -> error(s, 403, "凭据作用域不足")))
        .headers(
            h ->
                h.contentSecurityPolicy(
                        c -> c.policyDirectives("default-src 'none'; frame-ancestors 'none'"))
                    .frameOptions(f -> f.deny()));
    http.addFilterBefore(
        new OncePerRequestFilter() {
          @Override
          protected void doFilterInternal(
              HttpServletRequest q, HttpServletResponse s, FilterChain chain)
              throws IOException, ServletException {
            SecurityContextHolder.clearContext();
            var headers = Collections.list(q.getHeaders("Authorization"));
            if (headers.size() != 1 || !headers.getFirst().startsWith("Bearer ")) {
              error(s, 401, "请提供有效API凭据");
              return;
            }
            try {
              var principal = credentials.authenticate(headers.getFirst().substring(7));
              var context = SecurityContextHolder.createEmptyContext();
              context.setAuthentication(
                  new UsernamePasswordAuthenticationToken(principal, null, List.of()));
              SecurityContextHolder.setContext(context);
            } catch (ApiException e) {
              error(s, e.status, e.getMessage());
              return;
            } catch (DataAccessException e) {
              error(s, 503, "数据服务暂不可用");
              return;
            }
            try {
              chain.doFilter(q, s);
            } finally {
              SecurityContextHolder.clearContext();
            }
          }
        },
        UsernamePasswordAuthenticationFilter.class);
    return http.build();
  }
}
