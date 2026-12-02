import { useEffect, useState } from "react";
import type { RefObject } from "react";

export type SourceSelection = { quote: string; positionLabel?: string; page?: number };
export type SourceLocation = SourceSelection & { contentRevision: number; requestId: number; color?: string };

// Highlights are temporary browser ranges. The source DOM and original bytes stay intact.
export function useSourceAnnotation(root: RefObject<HTMLDivElement | null>, anchor: SourceLocation | undefined,
  revision: number, imageView: boolean, viewToken: string, page: number, maxPage: number, setPage: (page: number) => void) {
  const [status, setStatus] = useState("");
  useEffect(() => {
    const registry = (CSS as unknown as { highlights?: Map<string, unknown> }).highlights;
    registry?.delete("knowledge-personal-annotation");
    setStatus("");
    if (!anchor) return;
    if (anchor.contentRevision !== revision) { setStatus("此批注属于历史版本，请查看原版本记录。"); return; }
    if (imageView) {
      if (anchor.page && maxPage > 0 && anchor.page > maxPage) { setStatus("批注页码超出当前可预览范围，请核对记录的位置。"); return; }
      if (anchor.page && anchor.page !== page) setPage(anchor.page);
      setStatus(anchor.page ? `已转到批注关联页 ${anchor.page}；图像预览不显示文字高亮，可切换提取文字查找摘录。` : "图像预览不显示文字高亮，可切换提取文字查找摘录。");
      return;
    }
    let disposed = false;
    let attempts = 0;
    let timer: ReturnType<typeof setTimeout>;
    function locate() {
      if (disposed || !root.current) return;
      const nodes: Text[] = [];
      for (const body of root.current.querySelectorAll(".source-text, .note-markdown-preview, .document-content")) {
        const walker = document.createTreeWalker(body, NodeFilter.SHOW_TEXT);
        while (walker.nextNode()) nodes.push(walker.currentNode as Text);
      }
      const text = nodes.map(node => node.data).join("");
      const start = text.indexOf(anchor!.quote);
      if (start < 0) {
        if (++attempts < 10) { timer = setTimeout(locate, 150); return; }
        setStatus("当前查看方式未找到该摘录，请核对位置或切换源码、提取文字查看。"); return;
      }
      if (text.indexOf(anchor!.quote, start + 1) !== -1) {
        setStatus("该摘录出现多次，请根据批注位置核对，未自动选择段落。"); return;
      }
      const end = start + anchor!.quote.length;
      const range = document.createRange();
      let offset = 0;
      let started = false;
      for (const node of nodes) {
        const next = offset + node.length;
        if (!started && next > start) { range.setStart(node, start - offset); started = true; }
        if (started && next >= end) { range.setEnd(node, end - offset); break; }
        offset = next;
      }
      const HighlightClass = (window as unknown as { Highlight?: new (...ranges: Range[]) => unknown }).Highlight;
      const colors: Record<string, string> = { YELLOW: "#ffe49a", GREEN: "#bde8c7", BLUE: "#c6e2ff", PINK: "#ffd0e6" };
      root.current.style.setProperty("--reader-annotation-fill", colors[anchor!.color ?? "YELLOW"] ?? colors.YELLOW);
      if (registry && HighlightClass) registry.set("knowledge-personal-annotation", new HighlightClass(range));
      else { const selection = window.getSelection(); selection?.removeAllRanges(); selection?.addRange(range); }
      range.startContainer.parentElement?.scrollIntoView({ block: "center", behavior: "instant" });
      setStatus("已定位当前版本摘录。");
    }
    timer = setTimeout(locate, 0);
    return () => { disposed = true; clearTimeout(timer); registry?.delete("knowledge-personal-annotation"); };
  }, [anchor, imageView, viewToken, page, maxPage, revision, root, setPage]);
  return status;
}
