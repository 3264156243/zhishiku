import { useCallback, useEffect, useId, useRef, useState } from "react";
import type { CSSProperties, ReactNode } from "react";
import { createPortal } from "react-dom";
import { Button } from "antd";
import { CloseOutlined } from "@ant-design/icons";
import "./ReaderFloatingPanel.css";

interface PanelOptions { beforeClose?: () => boolean | Promise<boolean>; onClosed?: () => void }
interface ActivePanel { identity: object; close: () => Promise<boolean> }
let activePanel: ActivePanel | undefined;
let switching: Promise<unknown> = Promise.resolve();

/** Coordinates reading tools without dismissing another tool's unsaved draft. */
export function useReaderFloatingPanel(id: string, options: PanelOptions = {}) {
  const [open, setOpen] = useState(false);
  const identity = useRef({});
  const mounted = useRef(true), generation = useRef(0), current = useRef(options);
  const closing = useRef<Promise<boolean> | undefined>(undefined);
  const cancelClosing = useRef<(() => void) | undefined>(undefined);
  current.current = options;
  const closePanel = useCallback((abandonQueue: boolean) => {
    generation.current++;
    cancelClosing.current?.(); cancelClosing.current = undefined; closing.current = undefined;
    if (activePanel?.identity === identity.current) { activePanel = undefined; if (abandonQueue) switching = Promise.resolve(); }
    if (mounted.current) { setOpen(false); current.current.onClosed?.(); }
  }, []);
  const forceClose = useCallback(() => closePanel(true), [closePanel]);
  const requestClose = useCallback((): Promise<boolean> => {
    if (closing.current) return closing.current;
    const attempt = generation.current;
    const cancelled = new Promise<boolean>(resolve => { cancelClosing.current = () => resolve(false); });
    const pending = Promise.race([Promise.resolve().then(() => current.current.beforeClose?.() ?? true), cancelled]).then(allowed => {
      if (!mounted.current || attempt !== generation.current) return false;
      if (allowed) closePanel(false);
      return allowed;
    }).finally(() => { if (closing.current === pending) { closing.current = undefined; cancelClosing.current = undefined; } });
    closing.current = pending;
    return pending;
  }, [closePanel]);
  const requestOpen = useCallback((): Promise<boolean> => {
    const attempt = generation.current;
    const pending = switching.catch(() => undefined).then(async () => {
      if (!mounted.current || attempt !== generation.current) return false;
      const previous = activePanel;
      if (previous && previous.identity !== identity.current && !await previous.close()) return false;
      if (!mounted.current || attempt !== generation.current) return false;
      activePanel = { identity: identity.current, close: requestClose };
      setOpen(true);
      return true;
    });
    switching = pending;
    return pending;
  }, [requestClose]);
  useEffect(() => {
    mounted.current = true;
    setOpen(false);
    return () => {
      mounted.current = false; generation.current++;
      cancelClosing.current?.(); cancelClosing.current = undefined; closing.current = undefined;
      if (activePanel?.identity === identity.current) { activePanel = undefined; switching = Promise.resolve(); }
    };
  }, [id]);
  return { open, requestOpen, requestClose, forceClose };
}

/** No backdrop, outside-click dismissal or focus trap: the document remains operable. */
export default function ReaderFloatingPanel({ open, title, onClose, children, extra, footer, className = "", width = 460, keepMounted = false, container }: {
  open: boolean; title: ReactNode; onClose: () => void; children: ReactNode;
  extra?: ReactNode; footer?: ReactNode; className?: string; width?: number; keepMounted?: boolean; container?: HTMLElement;
}) {
  const heading = useId();
  const panel = useRef<HTMLElement>(null), close = useRef(onClose);
  close.current = onClose;
  useEffect(() => { if (panel.current) panel.current.inert = !open; }, [open]);
  useEffect(() => {
    if (!open) return;
    const previous = document.activeElement instanceof HTMLElement ? document.activeElement : undefined;
    panel.current?.focus({ preventScroll: true });
    const escape = (event: KeyboardEvent) => {
      if (event.key !== "Escape" || event.defaultPrevented) return;
      // Let higher-level confirmation and selection overlays handle their own Escape.
      const overlay = [...document.querySelectorAll<HTMLElement>(".ant-modal-wrap, .ant-select-dropdown:not(.ant-select-dropdown-hidden), .ant-popover:not(.ant-popover-hidden)")]
        .some(node => getComputedStyle(node).display !== "none" && node.getClientRects().length > 0);
      if (overlay) return;
      event.preventDefault(); event.stopPropagation(); close.current();
    };
    document.addEventListener("keydown", escape);
    return () => {
      document.removeEventListener("keydown", escape);
      if (previous?.isConnected && (panel.current?.contains(document.activeElement) || document.activeElement === document.body)) previous.focus({ preventScroll: true });
    };
  }, [open]);
  if (!open && !keepMounted) return null;
  return createPortal(<aside ref={panel} hidden={!open} aria-hidden={!open || undefined} tabIndex={open ? -1 : undefined}
    role={open ? "dialog" : undefined} aria-modal={open ? false : undefined} aria-labelledby={open ? heading : undefined}
    data-reader-panel={open ? "" : undefined} className={`reader-floating-panel ${className}`} style={{ "--reader-panel-width": `${width}px` } as CSSProperties}>
    <header className="reader-floating-panel-header"><h2 id={heading}>{title}</h2><div className="reader-floating-panel-actions">{extra}
      <Button type="text" icon={<CloseOutlined aria-hidden />} aria-label="关闭浮动面板" title="关闭（Esc）" onClick={onClose} />
    </div></header>
    <div className="reader-floating-panel-body">{children}</div>
    {footer && <footer className="reader-floating-panel-footer">{footer}</footer>}
  </aside>, container ?? document.body);
}
