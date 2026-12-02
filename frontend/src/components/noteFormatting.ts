export type TextRange = { start: number; end: number };
export type TextEdit = TextRange & { content: string };
export type FormatCommand =
  | "bold"
  | "italic"
  | "heading"
  | "bullet"
  | "number"
  | "task"
  | "quote"
  | "code"
  | "link"
  | "table";

function rangeInText(content: string, range: TextRange): TextRange {
  let start = Math.max(0, Math.min(range.start, content.length));
  let end = Math.max(start, Math.min(range.end, content.length));
  if (start > 0 && /[\uDC00-\uDFFF]/.test(content.charAt(start))) start--;
  if (end < content.length && /[\uDC00-\uDFFF]/.test(content.charAt(end)))
    end++;
  return { start, end };
}

function replace(
  content: string,
  range: TextRange,
  insertion: string,
  start = 0,
  end = insertion.length,
): TextEdit {
  return {
    content:
      content.slice(0, range.start) + insertion + content.slice(range.end),
    start: range.start + start,
    end: range.start + end,
  };
}

function wrap(
  content: string,
  range: TextRange,
  marker: string,
  placeholder: string,
): TextEdit {
  const selected = content.slice(range.start, range.end);
  if (
    selected.startsWith(marker) &&
    selected.endsWith(marker) &&
    selected.length >= marker.length * 2
  ) {
    return replace(
      content,
      range,
      selected.slice(marker.length, -marker.length),
    );
  }
  const outerStart = range.start - marker.length;
  const outerEnd = range.end + marker.length;
  const exactMarker =
    marker !== "*" ||
    (content.charAt(outerStart - 1) !== "*" &&
      content.charAt(outerEnd) !== "*");
  if (
    selected &&
    outerStart >= 0 &&
    exactMarker &&
    content.slice(outerStart, range.start) === marker &&
    content.slice(range.end, outerEnd) === marker
  ) {
    return replace(content, { start: outerStart, end: outerEnd }, selected);
  }
  const text = selected || placeholder;
  return replace(
    content,
    range,
    marker + text + marker,
    marker.length,
    marker.length + text.length,
  );
}

export function insertBlock(
  content: string,
  selection: TextRange,
  block: string,
): TextEdit {
  const range = rangeInText(content, selection);
  const before =
    range.start > 0 && !content.slice(0, range.start).endsWith("\n\n")
      ? "\n\n"
      : "";
  const after =
    range.end < content.length && !content.slice(range.end).startsWith("\n\n")
      ? "\n\n"
      : "";
  return replace(
    content,
    range,
    before + block + after,
    before.length,
    before.length + block.length,
  );
}

export function formatSelection(
  content: string,
  selection: TextRange,
  command: FormatCommand,
): TextEdit {
  const range = rangeInText(content, selection);
  const selected = content.slice(range.start, range.end);
  if (command === "bold") return wrap(content, range, "**", "加粗文字");
  if (command === "italic") return wrap(content, range, "*", "强调文字");
  if (command === "link") {
    const label = (selected || "链接文字").replace(/([\[\]\\])/g, "\\$1");
    return replace(
      content,
      range,
      `[${label}](https://)`,
      label.length + 3,
      label.length + 11,
    );
  }
  if (command === "code") {
    const longest = Math.max(
      2,
      ...Array.from(selected.matchAll(/`+/g), (match) => match[0].length),
    );
    const fence = "`".repeat(longest + 1);
    const text = selected || "代码内容";
    return insertBlock(content, range, `${fence}\n${text}\n${fence}`);
  }
  if (command === "table") {
    return insertBlock(
      content,
      range,
      "| 项目 | 说明 |\n| --- | --- |\n| " +
        (selected.replace(/\|/g, "\\|").replace(/\n/g, " ") || "内容") +
        " | 待补充 |",
    );
  }
  const start =
    range.start === 0 ? 0 : content.lastIndexOf("\n", range.start - 1) + 1;
  const selectedEnd =
    range.end > range.start && content.charAt(range.end - 1) === "\n"
      ? range.end - 1
      : range.end;
  const newline = content.indexOf("\n", selectedEnd);
  const end = newline === -1 ? content.length : newline;
  const lines = content.slice(start, end).split("\n");
  const prefixes = {
    heading: /^## /,
    bullet: /^- (?!\[[ xX]\] )/,
    number: /^\d+\. /,
    task: /^- \[[ xX]\] /,
    quote: /^> /,
  };
  const prefix = prefixes[command];
  const remove = lines.every((line) => prefix.test(line));
  const formatted = lines
    .map((line, index) => {
      if (remove) return line.replace(prefix, "");
      if (command === "heading") return "## " + line.replace(/^#{1,6} /, "");
      if (command === "number")
        return `${index + 1}. ${line.replace(prefix, "")}`;
      const marker = { bullet: "- ", task: "- [ ] ", quote: "> " }[command];
      return marker + line.replace(prefix, "");
    })
    .join("\n");
  return replace(content, { start, end }, formatted);
}

export const writingStructures = [
  {
    id: "meeting",
    title: "会议纪要",
    content:
      "## 会议主题\n\n## 时间与参与人\n\n## 讨论要点\n\n- \n\n## 决议\n\n## 待办事项\n\n| 事项 | 负责人 | 截止时间 |\n| --- | --- | --- |\n| 待补充 | 待补充 | 待补充 |",
  },
  {
    id: "project",
    title: "项目计划",
    content:
      "## 项目目标\n\n## 范围与交付\n\n## 里程碑\n\n| 阶段 | 交付内容 | 计划时间 |\n| --- | --- | --- |\n| 待补充 | 待补充 | 待补充 |\n\n## 风险与依赖\n\n## 下一步\n\n- [ ] ",
  },
  {
    id: "decision",
    title: "决策记录",
    content:
      "## 背景与问题\n\n## 备选方案\n\n## 决策依据\n\n## 决策结果\n\n## 影响与行动\n\n- [ ] ",
  },
];
