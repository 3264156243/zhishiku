package cn.zhixu.knowledge.common;

public class ApiException extends RuntimeException {
    public final int status;
    public ApiException(int status, String message) { super(message); this.status = status; }
    public static ApiException hidden() { return new ApiException(404, "资源不存在或无访问权限"); }
    public static ApiException forbidden() { return new ApiException(403, "无权执行此操作"); }
    public static ApiException conflict() { return new ApiException(409, "内容或状态已变更，请刷新后重试"); }
}
