import { useEffect, useId, useRef, useState } from "react";
import { Button, Popover } from "antd";
import { highlightText } from "../searchMatch";

/** Authorized result text only; the parent unmounts results on errors or scope changes. */
export default function SearchMatchPreview({ id, version, title, snippet, term, mode, locate, label = "正文命中" }: {
  id: number; version: number; title: string; snippet: string;
  term: string; mode: string; locate: () => void; label?: string;
}) {
  const [open, setOpen] = useState(false);
  const trigger = useRef<HTMLButtonElement>(null);
  const panelId = useId();
  useEffect(() => setOpen(false), [id, version, snippet, term, mode]);
  function close() { setOpen(false); trigger.current?.focus(); }
  function escape(event: React.KeyboardEvent) {
    if (event.key === "Escape") { event.preventDefault(); event.stopPropagation(); close(); }
  }
  return <Popover trigger="click" open={open} onOpenChange={setOpen} placement="bottom" autoAdjustOverflow destroyOnHidden
    classNames={{ root: "search-match-popover" }}
    content={<section id={panelId} className="search-match-preview" role="dialog" aria-label="正文匹配片段" onKeyDown={escape}>
      <div className="search-match-heading"><strong>正文匹配</strong><Button size="small" type="text" onClick={close}>关闭片段</Button></div>
      <p>{highlightText(snippet, term, mode)}</p>
      <Button size="small" onClick={() => { setOpen(false); locate(); }}>在原文中定位</Button>
    </section>}>
    <Button ref={trigger} size="small" type="text" className="search-result-match" aria-label={`查看正文匹配：${title}`}
      aria-expanded={open} aria-controls={open ? panelId : undefined} onKeyDown={escape}>{label}</Button>
  </Popover>;
}
