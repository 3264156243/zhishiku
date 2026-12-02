package cn.zhixu.knowledge.identity;

import cn.zhixu.knowledge.common.ApiException;
import java.nio.charset.StandardCharsets;

public final class PasswordRules {
    private PasswordRules() {}

    public static void validate(String password) {
        if (password.isBlank() || password.codePointCount(0, password.length()) < 8) {
            throw new ApiException(400, "密码至少需要8个字符");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ApiException(400, "密码的UTF-8编码不能超过72字节");
        }
    }
}
