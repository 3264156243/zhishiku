import { Alert, Button, Form, Input, Modal, Popconfirm, Select, Space, Spin, Tag } from "antd";
import { LinkOutlined } from "@ant-design/icons";
import { useEffect, useState } from "react";
import { api, json } from "../api";
import "./DocumentSharing.css";

interface Share {
  id: string;
  recipient: string;
  expiresAt: string;
  revokedAt: string | null;
}

interface Created {
  token: string;
  expiresAt: string;
}

const durations = [
  { value: 15, label: "15 分钟" },
  { value: 60, label: "1 小时" },
  { value: 1440, label: "1 天" },
  { value: 10080, label: "7 天" },
];

export default function DocumentSharing({ documentId, canCreate }: { documentId: number; canCreate: boolean }) {
  const [open, setOpen] = useState(false);
  return (
    <>
      <Button icon={<LinkOutlined aria-hidden />} onClick={() => setOpen(true)}>受控分享</Button>
      <Modal open={open} onCancel={() => setOpen(false)} title="资料分享链接" footer={null} destroyOnHidden>
        {open && <ShareSettings route={`/documents/${documentId}/shares`} canCreate={canCreate} />}
      </Modal>
    </>
  );
}

function ShareSettings({ route, canCreate }: { route: string; canCreate: boolean }) {
  const [shares, setShares] = useState<Share[]>();
  const [revision, setRevision] = useState(0);
  const [created, setCreated] = useState<Created>();
  const [saving, setSaving] = useState(false);
  const [listError, setListError] = useState("");
  const [error, setError] = useState("");
  const [feedback, setFeedback] = useState("");
  const [form] = Form.useForm<{ recipient: string; minutes: number }>();
  useEffect(() => {
    const controller = new AbortController();
    api<Share[]>(route, { signal: controller.signal })
      .then((data) => { if (!controller.signal.aborted) setShares(data); })
      .catch((failure) => { if (!controller.signal.aborted) setListError(failure.message); });
    return () => controller.abort();
  }, [route, revision]);

  function reload() {
    setShares(undefined);
    setListError("");
    setRevision((value) => value + 1);
  }

  const link = created ? `${location.origin}${location.pathname}#share=${created.token}` : "";

  return (
    <div className="share-settings">
      <p className="muted">链接仅限指定企业账号打开。接收人需已有资料阅读权限，转发链接不会扩大权限。</p>
      {error && <Alert type="error" showIcon message={error} />}
      {canCreate && <Form
        form={form}
        layout="vertical"
        initialValues={{ minutes: 60 }}
        onFinish={async ({ recipient, minutes }) => {
          setSaving(true);
          setError("");
          setFeedback("");
          try {
            setCreated(await api<Created>(route, json("POST", { recipient: recipient.trim(), minutes })));
            form.resetFields();
            reload();
          } catch (failure) {
            setError((failure as Error).message);
          } finally {
            setSaving(false);
          }
        }}
      >
        <Form.Item
          name="recipient" label="接收人企业账号"
          rules={[{ required: true, pattern: /^[a-zA-Z0-9_.-]{3,64}$/, message: "请输入完整企业账号" }]}
        >
          <Input maxLength={64} autoComplete="off" placeholder="输入完整账号" />
        </Form.Item>
        <Form.Item name="minutes" label="链接有效期"><Select options={durations} /></Form.Item>
        <Button aria-label="生成链接" type="primary" htmlType="submit" loading={saving} disabled={!!created}>生成链接</Button>
      </Form>}
      {created && (
        <section className="share-created" aria-label="新生成的分享链接">
          <p className="muted">链接仅在本次创建后展示，请复制后转交给指定接收人。</p>
          <Input aria-label="分享链接地址" readOnly value={link} onFocus={(event) => event.currentTarget.select()} />
          <Space wrap>
            <Button onClick={async () => {
              try {
                await navigator.clipboard.writeText(link);
                setFeedback("链接已复制");
              } catch {
                setFeedback("请选中上方地址并手动复制");
              }
            }}>复制链接</Button>
            <Button onClick={() => { setCreated(undefined); setFeedback(""); }}>完成</Button>
          </Space>
          <div role="status">{feedback}</div>
        </section>
      )}
      <section aria-labelledby="document-shares-heading">
        <h3 id="document-shares-heading">已创建的链接</h3>
        {listError ? (
          <Alert type="error" showIcon message={listError} action={<Button onClick={reload}>重新加载</Button>} />
        ) : !shares ? <Spin aria-label="正在读取链接" /> : shares.length === 0 ? (
          <p className="muted">暂无链接</p>
        ) : (
          <ul className="share-list">
            {shares.map((share) => {
              const expired = Date.parse(share.expiresAt) <= Date.now();
              return (
                <li key={share.id}>
                  <div>
                    <strong>{share.recipient}</strong>{" "}
                    <Tag color={share.revokedAt || expired ? undefined : "green"}>
                      {share.revokedAt ? "已撤销" : expired ? "已到期" : "已创建"}
                    </Tag>
                    <div className="muted">到期时间 {new Date(share.expiresAt).toLocaleString()}</div>
                  </div>
                  {!share.revokedAt && !expired && (
                    <Popconfirm title="撤销此链接？" description="接收人正在查看时，页面会自动重新检查权限并隐藏正文。" okText="确认撤销" cancelText="取消"
                      onConfirm={async () => {
                        setError("");
                        try {
                          await api(`${route}/${share.id}`, { method: "DELETE" });
                          setCreated(undefined);
                          setFeedback("");
                          reload();
                        } catch (failure) {
                          setError((failure as Error).message);
                        }
                      }}
                    >
                      <Button aria-label="撤销链接" danger>撤销链接</Button>
                    </Popconfirm>
                  )}
                </li>
              );
            })}
          </ul>
        )}
      </section>
    </div>
  );
}
