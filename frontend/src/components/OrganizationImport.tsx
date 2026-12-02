import { useRef, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Modal, Space, Table, Tag } from "antd";
import { ImportOutlined } from "@ant-design/icons";
import { api } from "../api";

interface ImportResult {
  digest: string; total: number; ready: number; failed: number; imported: number;
  committed: boolean; rows: { row: number; errors: string[] }[];
}

export default function OrganizationImport({ kind }: { kind: "departments" | "members" }) {
  const { message, modal } = App.useApp(), cache = useQueryClient();
  const [open, setOpen] = useState(false), [busy, setBusy] = useState(false);
  const [file, setFile] = useState<File>(), [result, setResult] = useState<ImportResult>();
  const [error, setError] = useState("");
  const input = useRef<HTMLInputElement>(null);
  const members = kind === "members", label = members ? "成员" : "部门";
  function template() {
    const content = members ? "账号,姓名,部门编码,初始密码\r\n" : "部门编码,部门名称,上级部门编码\r\n";
    const url = URL.createObjectURL(new Blob(["\uFEFF", content], { type: "text/csv;charset=utf-8" }));
    const link = document.createElement("a"); link.href = url; link.download = `${label}导入模板.csv`; link.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }
  function clear() { setFile(undefined); setResult(undefined); setError(""); if (input.current) input.current.value = ""; }
  function close() {
    if (busy) return;
    if (file && !result?.committed) {
      modal.confirm({ title: "关闭导入并清除本次文件？", content: "尚未导入的内容不会保存。", okText: "关闭并清除", onOk: () => { clear(); setOpen(false); } });
    } else { clear(); setOpen(false); }
  }
  async function process(commit: boolean) {
    if (!file) return;
    setBusy(true); setError("");
    try {
      const body = new FormData(); body.append("file", file);
      if (commit) body.append("digest", result!.digest);
      const next = await api<ImportResult>(`/admin/organization/import/${kind}/${commit ? "commit" : "preview"}`, { method: "POST", body });
      setResult(next);
      if (next.committed) {
        await Promise.all([cache.invalidateQueries({ queryKey: ["users"] }), cache.invalidateQueries({ queryKey: ["departments"] })]);
        setFile(undefined); if (input.current) input.current.value = "";
        message.success(`已导入${next.imported}条${label}记录`);
      }
    } catch (e) { setResult(undefined); setError((e as Error).message); }
    finally { setBusy(false); }
  }
  return <>
    <Button icon={<ImportOutlined aria-hidden />} onClick={() => setOpen(true)}>批量导入{label}</Button>
    <Modal title={`批量导入${label}`} open={open} onCancel={close} footer={<Space wrap>
      <Button disabled={busy} onClick={close}>关闭</Button>
      <Button disabled={!file || busy || result?.committed} loading={busy} onClick={() => void process(false)}>校验文件</Button>
      <Button type="primary" loading={busy} disabled={!file || busy || !result || result.failed > 0 || result.committed} onClick={() => void process(true)}>确认导入{result && !result.committed ? `（${result.ready}条）` : ""}</Button>
    </Space>} width={720} centered styles={{ body: { maxHeight: "calc(100dvh - 220px)", overflowY: "auto" } }} destroyOnHidden maskClosable={!busy} keyboard={!busy}>
      <p>使用UTF-8 CSV，每批最多100条、256KiB。整批校验通过后才导入，已有记录不会覆盖。</p>
      <p>{members ? "账号作为人员唯一标识。部门编码须已存在。新成员使用普通账号权限，首次登录须修改初始密码。文件中的初始密码只用于本次创建，请妥善保管。" : "部门编码唯一。上级部门可以来自已有部门或本文件，记录顺序不限，不允许循环层级。"}</p>
      <Space direction="vertical" style={{ width: "100%", marginBottom: 16 }}>
        <Button onClick={template}>下载{label}模板</Button>
        <label>{label}CSV文件 <input ref={input} type="file" accept=".csv,text/csv" disabled={busy} onChange={event => {
          const selected = event.target.files?.[0]; setResult(undefined); setError("");
          if (selected && (selected.size === 0 || selected.size > 262144)) { setFile(undefined); setError("CSV大小需在1字节至256KiB之间"); event.target.value = ""; }
          else setFile(selected);
        }} /></label>
      </Space>
      {error && <Alert type="error" showIcon message={error} />}
      {result && <>
        <Alert showIcon type={result.committed ? "success" : result.failed ? "warning" : "info"}
          message={result.committed ? `已导入${result.imported}条记录` : `共${result.total}条，可导入${result.ready}条，错误${result.failed}条`}
          description={!result.committed && result.failed ? "本次未写入任何记录。请修正文件后重新校验。" : undefined} />
        <Table size="small" rowKey="row" style={{ marginTop: 12 }} dataSource={result.rows} pagination={{ pageSize: 10, hideOnSinglePage: true }}
          columns={[{ title: "记录行", dataIndex: "row", width: 80 }, {
            title: "状态", width: 90, render: (_, row) => <Tag color={row.errors.length ? "error" : "success"}>{row.errors.length ? "需修正" : result.committed ? "已导入" : "可导入"}</Tag>,
          }, { title: "校验说明", render: (_, row) => row.errors.join("；") || "校验通过" }]} />
      </>}
    </Modal>
  </>;
}
