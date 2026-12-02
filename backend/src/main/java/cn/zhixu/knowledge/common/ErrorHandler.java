package cn.zhixu.knowledge.common;

import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

@RestControllerAdvice
public class ErrorHandler {
  @ExceptionHandler(DuplicateContentException.class)
  ResponseEntity<?> duplicateContent(DuplicateContentException e) {
    return ResponseEntity.status(409)
        .body(Map.of("message", e.getMessage(), "code", "DUPLICATE_CONTENT"));
  }

  @ExceptionHandler(ApiException.class)
  ResponseEntity<?> business(ApiException e) {
    return ResponseEntity.status(e.status).body(Map.of("message", e.getMessage()));
  }

  @ExceptionHandler(MethodArgumentNotValidException.class)
  ResponseEntity<?> validation(MethodArgumentNotValidException e) {
    return ResponseEntity.badRequest().body(Map.of("message", "输入内容不符合要求，请检查长度和格式"));
  }

  @ExceptionHandler(DuplicateKeyException.class)
  ResponseEntity<?> duplicate(DuplicateKeyException e) {
    return ResponseEntity.status(409).body(Map.of("message", "记录已存在，请刷新检查"));
  }

  @ExceptionHandler(DataIntegrityViolationException.class)
  ResponseEntity<?> constraint(DataIntegrityViolationException e) {
    return ResponseEntity.status(409).body(Map.of("message", "数据存在关联约束，请刷新后检查关联记录"));
  }

  @ExceptionHandler(MaxUploadSizeExceededException.class)
  ResponseEntity<?> tooLarge(MaxUploadSizeExceededException e) {
    return ResponseEntity.status(413).body(Map.of("message", "文件超出允许大小"));
  }

  @ExceptionHandler(DataAccessException.class)
  ResponseEntity<?> database(DataAccessException e) {
    return ResponseEntity.status(503).body(Map.of("message", "数据服务暂不可用，请稍后重试"));
  }
}
