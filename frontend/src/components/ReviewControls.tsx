import { Alert, Button, Input, Modal } from "antd";
import { useQuery } from "@tanstack/react-query";
import { useId, useState } from "react";
import { api } from "../api";
import ReviewReminder from "./ReviewReminder";

export function ReviewGuidance({ id, revision = 0, pending }: {
  id: number; revision?: number; pending: boolean;
}) {
  const guidance = useQuery({
    queryKey: ["review-guidance", id, revision],
    queryFn: ({ signal }) => api<{ reviewers: string[]; reason?: string }>(
      `/documents/${id}/review-guidance?revision=${revision}`, { signal },
    ),
    retry: false,
    gcTime: 0,
    refetchInterval: 5000,
  });
  if (guidance.isError) return <Alert type="warning" message="暂时无法核对审核人，请刷新后重试。" />;
  if (!guidance.data) return null;
  const { reviewers, reason } = guidance.data;
  return (
    <div className="review-guidance">
      {pending && <ReviewReminder id={id} revision={revision} />}
      {reason && !pending && <Alert type="warning" message="已退回草稿" description={<div className="review-reason">{reason}</div>} />}
      {reviewers.length ? (
        <p className="muted">{pending ? "可处理本次审核" : "可审核此资料"} · {reviewers.join("、")}。请对方在「审核中心 → 待我审核」处理。</p>
      ) : (
        <Alert type="warning" message="暂时没有可审核此资料的成员"
          description="请让知识库负责人在「管理成员」中添加另一位审核者。受限资料还需授予相应的文档访问权限。" />
      )}
    </div>
  );
}

export function ReviewReject({ label, busy, confirm }: {
  label: string; busy: boolean; confirm: (reason: string) => Promise<boolean>;
}) {
  const [open, setOpen] = useState(false);
  const [reason, setReason] = useState("");
  const field = useId();
  return (
    <>
      <Button disabled={busy} onClick={() => { setReason(""); setOpen(true); }}>{label}</Button>
      <Modal
        title={label}
        zIndex={1600}
        open={open}
        onCancel={() => { if (!busy) setOpen(false); }}
        okText="确认退回"
        cancelText="取消"
        confirmLoading={busy}
        okButtonProps={{ disabled: !reason.trim() }}
        onOk={async () => { if (await confirm(reason.trim())) setOpen(false); }}
      >
        <label htmlFor={field}>退回原因</label>
        <Input.TextArea id={field} value={reason} autoSize={{ minRows: 3, maxRows: 6 }}
          maxLength={500} showCount onChange={(event) => setReason(event.target.value)}
          placeholder="说明需要修改的内容，提交人可在审核中心查看" />
      </Modal>
    </>
  );
}
