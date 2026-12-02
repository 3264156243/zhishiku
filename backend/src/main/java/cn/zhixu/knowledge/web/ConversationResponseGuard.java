package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.security.WebGenerationAuthorization;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

@RestControllerAdvice(assignableTypes = ConversationController.class)
public class ConversationResponseGuard implements ResponseBodyAdvice<Object> {
  public boolean supports(
      MethodParameter type, Class<? extends HttpMessageConverter<?>> converter) {
    return true;
  }

  public Object beforeBodyWrite(
      Object body,
      MethodParameter type,
      MediaType media,
      Class<? extends HttpMessageConverter<?>> converter,
      ServerHttpRequest request,
      ServerHttpResponse response) {
    if (request instanceof ServletServerHttpRequest servlet
        && servlet.getServletRequest().getAttribute(WebGenerationAuthorization.ATTRIBUTE)
            instanceof WebGenerationAuthorization guard) {
      try {
        guard.verify();
      } catch (RuntimeException invalid) {
        guard.clear();
        throw invalid;
      }
    }
    return body;
  }
}
