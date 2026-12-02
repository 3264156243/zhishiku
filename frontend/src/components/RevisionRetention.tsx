import { useEffect, useState } from "react";
import {
  Alert,
  App,
  Button,
  InputNumber,
  Modal,
  Popconfirm,
  Space,
  Table,
} from "antd";
import { api, json } from "../api";

interface RetentionItem {
  number: number;
  version: number;
  filename: string;
  state: string;
  byteSize: number;
}
interface RetentionPlan {
  documentVersion: number;
  keepCount: number;
  releasedBytes: number;
  candidates: RetentionItem[];
  hold?: { active: boolean; reason?: string };
}
export default function RevisionRetention({
  documentId,
  onChanged,
}: {
  documentId: number;
  onChanged: () => Promise<void>;
}) {
  const { message } = App.useApp();
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [count, setCount] = useState(100);
  const [plan, setPlan] = useState<RetentionPlan>();
  const [error, setError] = useState("");
  useEffect(()=>{
    const changed=(event:Event)=>{if((event as CustomEvent<{documentId:number}>).detail?.documentId===documentId)setPlan(undefined);};
    window.addEventListener("knowledge-retention-hold-changed",changed);
    return()=>window.removeEventListener("knowledge-retention-hold-changed",changed);
  },[documentId]);
  async function preview(initial = false) {
    setBusy(true);
    setError("");
    setPlan(undefined);
    try {
      const result = await api<RetentionPlan>(
        `/documents/${documentId}/versions/retention${initial ? "" : `?keepCount=${count}`}`,
      );
      setPlan(result);
      setCount(result.keepCount);
    } catch (failure) {
      setError((failure as Error).message);
    } finally {
      setBusy(false);
    }
  }
  async function apply() {
    if (!plan) return;
    setBusy(true);
    setError("");
    try {
      await api(
        `/documents/${documentId}/versions/retention/cleanup`,
        json("POST", {documentVersion:plan.documentVersion,keepCount:plan.keepCount,candidates:plan.candidates}),
      );
      await onChanged();
      setOpen(false);
      setPlan(undefined);
      message.success(
        plan.candidates.length ? "历史版本已清理" : "保留数量已保存",
      );
    } catch (failure) {
      setError((failure as Error).message);
      setPlan(undefined);
    } finally {
      setBusy(false);
    }
  }
  return (
    <>
      <Button
        onClick={() => {
          setOpen(true);
          void preview(true);
        }}
      >
        历史版本清理
      </Button>
      <Modal
        title="历史版本清理"
        open={open}
        footer={null}
        width={850}
        onCancel={() => {
          if (!busy) setOpen(false);
        }}
        destroyOnHidden
      >
        <Alert
          type="info"
          showIcon
          message="由有知识库管理权限的成员手动确认执行"
          description="按版本号保留最新的已发布或已撤销版本。当前发布版与未完成修订始终保留，实际保留数可能高于设置值。"
        />
        <Space wrap className="reader-actions">
          <label htmlFor={`retention-${documentId}`}>
            保留最近已结束版本数
          </label>
          <InputNumber
            id={`retention-${documentId}`}
            aria-label="保留最近已结束版本数"
            min={1}
            max={100}
            precision={0}
            value={count}
            disabled={busy}
            onChange={(value) => {
              setCount(value ?? 1);
              setPlan(undefined);
            }}
          />
          <Button loading={busy} onClick={() => void preview()}>
            预览清理
          </Button>
        </Space>
        {error && <Alert type="error" showIcon message={error} />}
        {plan && (
          <>
            {plan.hold?.active&&<Alert className="content-alert" type="warning" showIcon message="资料已保留冻结，当前不能清理历史版本" description={plan.hold.reason}/>}
            <p>
              {plan.hold?.active?"冻结保护的预览范围：":"将清理 "}{plan.candidates.length} 个历史版本，{plan.hold?.active?"对应保留容量 ":"释放保留容量 "}
              {plan.releasedBytes.toLocaleString()} 字节。
            </p>
            <Table<RetentionItem>
              rowKey="number"
              dataSource={plan.candidates}
              size="small"
              scroll={{ x: 500 }}
              columns={[
                { title: "版本", render: (_, item) => `V${item.number}` },
                { title: "原文件", dataIndex: "filename" },
                {
                  title: "状态",
                  dataIndex: "state",
                  render: (value) =>
                    value === "PUBLISHED" ? "已发布" : "已撤销",
                },
                {
                  title: "保留字节",
                  dataIndex: "byteSize",
                  render: (value) => value.toLocaleString(),
                },
              ]}
              locale={{ emptyText: "当前保留范围内的版本均受保护" }}
            />
            <Alert
              className="content-alert"
              type="warning"
              showIcon
              message="清理后历史链接显示已清理，审计记录继续保留。容量按逻辑版本计量，原件文件的磁盘回收在后续存储治理中处理。"
            />
            {plan.candidates.length ? (
              <Popconfirm
                title={`确认清理这${plan.candidates.length}个历史版本？`}
                description="确认前请核对预览清单。"
                onConfirm={apply}
              >
                <Button danger loading={busy} disabled={plan.hold?.active}>
                  确认清理历史版本
                </Button>
              </Popconfirm>
            ) : (
              <Button loading={busy} disabled={plan.hold?.active} onClick={() => void apply()}>
                保存保留数量
              </Button>
            )}
          </>
        )}
      </Modal>
    </>
  );
}
