import { useEffect, useRef, useState } from "react";
import { Alert, Button, Space } from "antd";
import { api, json } from "../api";
import "./EditLease.css";

type LeaseState = {
  active: boolean; mine: boolean; holderId: number | null; holderName: string | null;
  expiresAt: string | null; fence: number | null; serverTime: string;
};
type Grant = { token: string; fence: number; deadline: number };

export function useEditLease(documentId: number, enabled: boolean, acquireOnOpen = false) {
  const [state, setState] = useState<LeaseState>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [verified, setVerified] = useState(false);
  const [remaining, setRemaining] = useState(0);
  const grant = useRef<Grant | null>(null);
  const request = useRef<AbortController | null>(null);
  const generation = useRef(0);
  const nextRenew = useRef(0);
  const endpoint = `/documents/${documentId}/edit-lease`;
  function relinquish(token: string, fence: number) {
    void api(endpoint + "/release", { ...json("POST", { token, fence }), keepalive: true }).catch(() => {});
  }

  function accept(result: LeaseState, started: number) {
    setState(result);
    const current = grant.current;
    if (!current) { setVerified(false); return; }
    if (!result.active || !result.mine || result.fence !== current.fence) {
      grant.current = null;
      setVerified(false);
      setError("编辑占用已失效，未保存的内容仍保留。请重新开始编辑后再保存。");
      return;
    }
    // Use server duration and a monotonic clock; wall-clock changes cannot extend a lease.
    current.deadline = started + Math.max(0, Date.parse(result.expiresAt ?? "") - Date.parse(result.serverTime));
    setRemaining(Math.max(0, Math.ceil((current.deadline - performance.now()) / 1000)));
    setVerified(current.deadline > performance.now());
  }

  async function perform(action: "status" | "acquire" | "renew" | "release") {
    if (!enabled || request.current) return;
    if ((action === "renew" || action === "release") && !grant.current) return;
    const controller = new AbortController();
    request.current = controller;
    const run = generation.current;
    const started = performance.now();
    setBusy(true);
    try {
      if (action === "release") {
        await api(endpoint + "/release", { ...json("POST", { token: grant.current!.token, fence: grant.current!.fence }), signal: controller.signal });
        if (run !== generation.current) return;
        grant.current = null; setVerified(false); setError("");
        setState(current => current ? { ...current, active: false, mine: false, holderId: null, holderName: null, expiresAt: null, fence: null } : current);
      } else {
        const options = action === "status" ? { signal: controller.signal }
          : { ...json("POST", action === "renew" ? { token: grant.current!.token, fence: grant.current!.fence } : {}),
              signal: action === "acquire" ? AbortSignal.timeout(15000) : controller.signal };
        const result = await api<LeaseState & { token?: string }>(endpoint + (action === "renew" ? "/renew" : ""), options);
        if (run !== generation.current || controller.signal.aborted) {
          // The modal closed while the server was granting the lease.
          if (action === "acquire" && result.token && result.fence !== null) relinquish(result.token, result.fence);
          return;
        }
        if (action === "acquire") {
          if (!result.token || result.fence === null) throw new Error("未收到编辑凭证，请刷新占用状态后重试。");
          grant.current = { token: result.token, fence: result.fence, deadline: 0 };
          nextRenew.current = performance.now() + 60000;
        }
        setError("");
        accept(result, started);
        if (action === "renew") nextRenew.current = performance.now() + 60000;
        return result;
      }
    } catch (failure) {
      if (run !== generation.current || controller.signal.aborted) return;
      setVerified(false);
      setError((failure as Error).message + "。未保存的内容仍保留，请刷新状态后重试。");
    } finally {
      if (request.current === controller) { request.current = null; setBusy(false); }
    }
  }

  // Keep timer callbacks current without restarting the lease on every render.
  const work = useRef(perform);
  work.current = perform;
  useEffect(() => {
    generation.current++;
    setState(undefined); setError(""); setVerified(false); setBusy(false);
    if (!enabled) return;
    const run = generation.current;
    void work.current("status").then(status => {
      if (acquireOnOpen && run === generation.current && status && !status.active) void work.current("acquire");
    });
    const poll = setInterval(() => {
      if (grant.current && performance.now() >= nextRenew.current) void work.current("renew");
      else void work.current("status");
    }, 15000);
    const tick = setInterval(() => {
      const seconds = grant.current ? Math.max(0, Math.ceil((grant.current.deadline - performance.now()) / 1000)) : 0;
      setRemaining(seconds);
      if (grant.current && seconds <= 0) {
        setVerified(false);
        setError("编辑占用已到期，未保存的内容仍保留。请刷新状态后重新开始编辑。");
      }
    }, 1000);
    return () => {
      generation.current++;
      clearInterval(poll); clearInterval(tick);
      request.current?.abort(); request.current = null;
      const current = grant.current;
      grant.current = null;
      if (current) relinquish(current.token, current.fence);
    };
  }, [documentId, enabled, acquireOnOpen]);

  const canWrite = enabled && verified && remaining > 0;
  return {
    state, busy, error, remaining, canWrite, held: !!grant.current,
    acquire: () => perform("acquire"), renew: () => perform("renew"),
    release: () => perform("release"), refresh: () => perform("status"),
    headers: (): Record<string, string> => {
      const current = grant.current;
      if (!enabled || !verified || !current || current.deadline <= performance.now()) throw new Error("请先取得有效的编辑占用，再保存修改");
      return { "X-Edit-Lease": current.token, "X-Edit-Fence": String(current.fence) };
    },
  };
}

export function EditLease({ lease, disabled, dirty }: { lease: ReturnType<typeof useEditLease>; disabled: boolean; dirty: boolean }) {
  return <section className="edit-lease" aria-label="协作编辑占用">
    <div className="edit-lease-summary" role="status">
      <strong>{lease.canWrite ? "当前窗口正在编辑" : lease.state?.active ? `${lease.state.holderName ?? "其他成员"}正在编辑${lease.state.mine ? "（另一个窗口）" : ""}` : lease.state ? "当前无人占用" : "正在读取编辑状态"}</strong>
      <span className="muted">{lease.state?.active && lease.state.expiresAt
        ? `占用至 ${new Date(lease.state.expiresAt).toLocaleTimeString()}${lease.canWrite ? ` · 剩余 ${lease.remaining} 秒，自动续期` : ""}`
        : "开始编辑后可修改资料信息或修订内容，其他成员仍可阅读和审核。"}</span>
    </div>
    <Space wrap>
      {lease.held ? <>
        <Button size="small" disabled={disabled || lease.busy} onClick={() => void lease.renew()}>续期</Button>
        <Button size="small" disabled={disabled || lease.busy || dirty} title={dirty ? "请先保存修改或关闭编辑并放弃草稿" : undefined} onClick={() => void lease.release()}>结束编辑</Button>
      </> : <Button size="small" type="primary" disabled={disabled || lease.busy || !lease.state || lease.state.active} onClick={() => void lease.acquire()}>开始编辑</Button>}
      <Button size="small" disabled={disabled || lease.busy} onClick={() => void lease.refresh()}>刷新占用</Button>
    </Space>
    {lease.error && <Alert type="warning" showIcon message={lease.error} />}
  </section>;
}
