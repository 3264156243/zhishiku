import { diffLines } from "diff";

export interface DiffRow {
  kind: "added" | "removed" | "unchanged";
  oldLine: number | null;
  newLine: number | null;
  text: string;
  ending: "LF" | "CRLF" | "NONE";
}
export type DiffResult =
  | { status: "ready"; rows: DiffRow[]; added: number; removed: number }
  | { status: "limited"; reason: string };

export function compareLines(before: string, after: string): DiffResult {
  if (before.length + after.length > 2_000_000) {
    return {
      status: "limited",
      reason: "正文较长，请使用全文对照或下载原件核对。",
    };
  }
  const lineCount = (text: string) => text.split("\n").length;
  if (lineCount(before) + lineCount(after) > 20_000) {
    return {
      status: "limited",
      reason: "正文行数较多，请使用全文对照或下载原件核对。",
    };
  }
  const changes = diffLines(before, after, {
    timeout: 1000,
    maxEditLength: 4000,
  });
  if (!changes) {
    return {
      status: "limited",
      reason: "版本变化较多，请使用全文对照核对完整内容。",
    };
  }
  const rows: DiffRow[] = [];
  let oldLine = 0;
  let newLine = 0;
  let added = 0;
  let removed = 0;
  for (const change of changes) {
    if (!change.value) continue;
    const lines = change.value.split("\n");
    if (lines.at(-1) === "") lines.pop();
    const kind = change.added
      ? "added"
      : change.removed
        ? "removed"
        : "unchanged";
    for (const [index, line] of lines.entries()) {
      const hasNewline =
        index < lines.length - 1 || change.value.endsWith("\n");
      const ending = !hasNewline ? "NONE" : line.endsWith("\r") ? "CRLF" : "LF";
      if (kind !== "added") oldLine++;
      if (kind !== "removed") newLine++;
      if (kind === "added") added++;
      if (kind === "removed") removed++;
      rows.push({
        kind,
        oldLine: kind === "added" ? null : oldLine,
        newLine: kind === "removed" ? null : newLine,
        text: ending === "CRLF" ? line.slice(0, -1) : line,
        ending,
      });
    }
  }
  return { status: "ready", rows, added, removed };
}
