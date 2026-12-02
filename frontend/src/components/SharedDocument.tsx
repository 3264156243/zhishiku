import { Alert, Button, Space, Spin } from "antd";
import { useEffect, useState } from "react";
import { api, ApiError, json } from "../api";
import "./DocumentSharing.css";

interface SharedPreview {
  title: string;
  content: string;
  expiresAt: string;
  serverTime: string;
  documentVersion: number;
}

export default function SharedDocument({
  token, accountName, onClose, onLogout,
}: {
  token: string;
  accountName: string;
  onClose: () => void;
  onLogout: () => void;
}) {
  const [preview, setPreview] = useState<SharedPreview>();
  const [error, setError] = useState("");
  const [revision, setRevision] = useState(0);

  useEffect(() => {
    let request: AbortController | undefined;
    let expiry: ReturnType<typeof setTimeout> | undefined;
    let heartbeat: ReturnType<typeof setTimeout> | undefined;
    function clear() {
      request?.abort();
      clearTimeout(expiry);
      clearTimeout(heartbeat);
      setPreview(undefined);
      setError("");
    }
    function hide(failure: unknown) {
      clear();
      setError(failure instanceof ApiError && failure.status === 404
        ? "此链接不可用。请检查当前账号，或联系分享人。"
        : "暂时无法打开链接，请重新检查。");
    }
    function recheck(controller: AbortController, documentVersion: number) {
      heartbeat = setTimeout(async () => {
        try {
          const result = await api<{ documentVersion: number }>("/document-shares/status", {
            ...json("POST", { token }),
            signal: AbortSignal.any([controller.signal, AbortSignal.timeout(4000)]),
          });
          if (controller.signal.aborted) return;
          if (result.documentVersion !== documentVersion) load();
          else recheck(controller, documentVersion);
        } catch (failure) {
          if (!controller.signal.aborted) hide(failure);
        }
      }, 5000);
    }
    function load() {
      clear();
      if (document.visibilityState === "hidden") return;
      if (!/^[a-zA-Z0-9_-]{43}$/.test(token)) {
        setError("此链接不可用");
        return;
      }
      const controller = new AbortController();
      request = controller;
      const started = performance.now();
      api<SharedPreview>("/document-shares/resolve", {
        ...json("POST", { token }),
        signal: controller.signal,
      }).then((value) => {
        if (controller.signal.aborted) return;
        const remaining = Date.parse(value.expiresAt) - Date.parse(value.serverTime) - (performance.now() - started);
        if (remaining <= 0) {
          setError("此链接已到期");
          return;
        }
        setPreview(value);
        expiry = setTimeout(() => {
          clear();
          setError("此链接已到期");
        }, remaining);
        recheck(controller, value.documentVersion);
      }).catch((failure) => {
        if (!controller.signal.aborted) hide(failure);
      });
    }
    load();
    document.addEventListener("visibilitychange", load);
    window.addEventListener("pagehide", clear);
    const restore = (event: PageTransitionEvent) => { if (event.persisted) load(); };
    window.addEventListener("pageshow", restore);
    return () => {
      request?.abort();
      clearTimeout(expiry);
      clearTimeout(heartbeat);
      document.removeEventListener("visibilitychange", load);
      window.removeEventListener("pagehide", clear);
      window.removeEventListener("pageshow", restore);
    };
  }, [token, revision]);

  return (
    <main className="shared-document">
      <header className="shared-document-header">
        <div>
          <strong>知序 · 受控分享</strong>
          <div className="muted">{accountName}</div>
        </div>
        <Space wrap>
          <Button onClick={onClose}>返回工作台</Button>
          <Button onClick={onLogout}>切换账号</Button>
        </Space>
      </header>
      <div className="shared-document-body">
        <div className="shared-document-status">
          <span className="muted">企业资料 · 只读预览</span>
          <Button onClick={() => { setPreview(undefined); setError(""); setRevision((value) => value + 1); }}>
            重新检查权限
          </Button>
        </div>
        {error ? <Alert type="warning" showIcon message={error} /> : !preview ? (
          <Spin aria-label="正在检查分享权限" />
        ) : (
          <article>
            <h1>{preview.title}</h1>
            <p className="muted">链接到期 {new Date(preview.expiresAt).toLocaleString()}</p>
            <div className="shared-document-text">{preview.content || "没有可预览的正文"}</div>
          </article>
        )}
      </div>
    </main>
  );
}
