import type { Library } from "./api";

export const libraryPermissionLabels: Record<string, string> = {
  READ: "阅读", EDIT: "编辑", REVIEW: "审核", PUBLISH: "发布", DOWNLOAD: "下载", MANAGE: "管理",
};

export function hasPermission(library: Library | undefined, permission: string) {
  if (!library) return false;
  if (Array.isArray(library.permissions)) return library.permissions.includes(permission);
  const role = library.memberRole;
  // Legacy responses have no explicit dictionary; match the server's default grants.
  if (permission === "READ") return ["OWNER", "READER", "EDITOR", "REVIEWER"].includes(role);
  if (permission === "EDIT") return ["OWNER", "EDITOR", "REVIEWER"].includes(role);
  if (permission === "REVIEW") return ["OWNER", "REVIEWER"].includes(role);
  if (permission === "PUBLISH") return role === "OWNER";
  if (permission === "MANAGE") return ["OWNER", "MANAGER"].includes(role);
  if (permission === "DOWNLOAD") return library.canDownload;
  return false;
}
