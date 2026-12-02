export const roleLabels: Record<string, string> = {
  OWNER: "负责人",
  REVIEWER: "审核者",
  EDITOR: "编辑",
  READER: "读者",
};
export const statuses: Record<string, string> = {
  DRAFT: "草稿",
  PENDING: "待审核",
  PUBLISHED: "已发布",
};
export const parseStates: Record<string, string> = {
  READY: "处理完成",
  SUCCEEDED: "处理完成",
  QUEUED: "等待处理",
  RUNNING: "处理中",
  RETRY_WAIT: "等待重试",
  FAILED: "处理失败",
  CANCELLED: "已取消",
};
