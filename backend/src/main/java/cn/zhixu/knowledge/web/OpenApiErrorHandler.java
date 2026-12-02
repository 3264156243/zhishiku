package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.security.OpenApiSecurityConfig;
import java.io.IOException;
import java.util.Map;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

@RestControllerAdvice(assignableTypes = OpenKnowledgeController.class)
@Order(-1)
public class OpenApiErrorHandler {
  private ResponseEntity<?> response(int status, String message) {
    return response(status, message, null);
  }

  private ResponseEntity<?> response(int status, String message, String retryAfter) {
    var builder = ResponseEntity.status(status).header("Cache-Control", "no-store");
    if (retryAfter != null) builder.header("Retry-After", retryAfter);
    return builder.body(
        Map.of("apiVersion", "v1", "code", OpenApiSecurityConfig.code(status), "message", message));
  }

  @ExceptionHandler(ApiException.class)
  ResponseEntity<?> business(ApiException e) {
    String retryAfter =
        e instanceof cn.zhixu.knowledge.conversation.GenerationAttemptService.InProgress
            ? "1"
            : null;
    return response(e.status, e.getMessage(), retryAfter);
  }

  @ExceptionHandler({
    MissingServletRequestParameterException.class,
    MethodArgumentTypeMismatchException.class,
    MissingServletRequestPartException.class,
    HttpMessageNotReadableException.class
  })
  ResponseEntity<?> input(Exception e) {
    return response(400, "请检查必填参数及数字格式");
  }

  @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
  ResponseEntity<?> media(Exception e) {
    return response(415, "请求内容类型不支持");
  }

  @ExceptionHandler(MaxUploadSizeExceededException.class)
  ResponseEntity<?> tooLarge(Exception e) {
    return response(413, "上传文件或请求体超过限制");
  }

  @ExceptionHandler(IOException.class)
  ResponseEntity<?> storage(Exception e) {
    return response(503, "文件读取暂不可用，请使用相同请求标识重试");
  }

  @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
  ResponseEntity<?> method(Exception e) {
    return response(405, "接口方法不支持");
  }

  @ExceptionHandler(DataAccessException.class)
  ResponseEntity<?> database(Exception e) {
    return response(503, "数据服务暂不可用");
  }
}
