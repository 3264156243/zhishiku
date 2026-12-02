export const passwordLengthRule = {
  async validator(_rule: unknown, value?: string) {
    if (!value) return;
    if (Array.from(value).length < 8) {
      throw new Error("密码至少需要8个字符");
    }
    if (new TextEncoder().encode(value).length > 72) {
      throw new Error("密码的UTF-8编码不能超过72字节");
    }
  },
};
