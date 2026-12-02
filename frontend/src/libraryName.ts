export function libraryNameError(value: unknown) {
  const name = typeof value === "string" ? value.trim() : "";
  return name && Array.from(name).length <= 100 ? undefined : "知识库名称需为 1 至 100 个字符";
}

export const libraryNameRule = {
  async validator(_rule: unknown, value: unknown) {
    const error = libraryNameError(value);
    if (error) throw new Error(error);
  },
};
