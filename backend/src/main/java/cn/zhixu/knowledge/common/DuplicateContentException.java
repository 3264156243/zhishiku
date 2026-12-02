package cn.zhixu.knowledge.common;

public final class DuplicateContentException extends ApiException {
  public DuplicateContentException() {
    super(409, "当前知识库已有相同内容，可跳过本次文件，原资料保持不变");
  }
}
