import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  App,
  Alert,
  Button,
  Dropdown,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Table,
  Tag,
} from "antd";
import { SettingOutlined } from "@ant-design/icons";
import { api, json } from "../api";
import type { Library, Member } from "../api";
import { hasPermission } from "../permissions";
import { libraryNameRule } from "../libraryName";
import RetentionHold from "./RetentionHold";
import RecycleReview from "./RecycleReview";
import DocumentPurge from "./DocumentPurge";
import PurgeHistory from "./PurgeHistory";

interface LibraryCapacity {
  usedBytes: number;
  reservedBytes: number;
  availableBytes: number;
  usedDocuments: number;
  reservedDocuments: number;
  availableDocuments: number | null;
}

const toMiB = (bytes: number) => (bytes / 1048576).toFixed(2);

interface RecycledDocument {
  id: number;
  title: string;
  status: string;
  version: number;
  deletedAt: string;
  restoreUntil: string;
  restorable: boolean;
}
export default function LibraryActions({
  library,
  onRemoved,
}: {
  library: Library;
  onRemoved: () => void;
}) {
  const { message, modal } = App.useApp();
  const cache = useQueryClient();
  const [panel, setPanel] = useState<"settings" | "recycle" | "owner">();
  const [busy, setBusy] = useState(false);
  const [purge, setPurge] = useState<{ id: number; receiptOnly: boolean }>();
  const [target, setTarget] = useState<number>();
  const [settingsVersion, setSettingsVersion] = useState(library.version);
  const [form] = Form.useForm();
  const capacity = useQuery({
    queryKey: ["library-capacity", library.id],
    queryFn: () => api<LibraryCapacity>(`/libraries/${library.id}/capacity`),
    enabled: panel === "settings",
    retry: false,
    gcTime: 0,
  });
  const members = useQuery({
    queryKey: ["members", library.id],
    queryFn: () => api<Member[]>(`/libraries/${library.id}/members`),
    enabled: panel === "owner",
  });
  const recycled = useQuery({
    queryKey: ["recycled-documents", library.id],
    queryFn: () =>
      api<RecycledDocument[]>(`/libraries/${library.id}/recycle-bin`),
    enabled: panel === "recycle",
    refetchInterval: panel === "recycle" ? 5000 : false,
    retry: false,
    gcTime: 0,
  });
  async function execute(
    action: () => Promise<unknown>,
    text: string,
    close = true,
  ) {
    setBusy(true);
    try {
      await action();
      await cache.invalidateQueries();
      if (close) setPanel(undefined);
      message.success(text);
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      setBusy(false);
    }
  }
  function lifecycle(action: string) {
    const labels: Record<string, string> = {
      archive: "归档为只读",
      activate: "恢复为活动知识库",
      delete: "移入回收站",
    };
    modal.confirm({
      title: `将“${library.name}”${labels[action]}？`,
      content:
        action === "delete"
          ? "库及其资料将退出阅读和搜索，可在回收站中恢复。"
          : action === "archive"
            ? "已发布资料仍可按权限阅读。上传、审核发布和资料处理暂停，恢复活动状态后可继续。"
            : "恢复后可继续上传和审核，排队的资料会恢复处理。",
      okText: "确认",
      onOk: () =>
        execute(async () => {
          await api(
            `/libraries/${library.id}/lifecycle`,
            json("POST", { action, version: library.version }),
          );
          if (action === "delete") onRemoved();
        }, "知识库状态已更新"),
    });
  }
  return (
    <>
      <Dropdown
        menu={{
          items: [
            {
              key: "settings",
              label: "名称与容量",
              disabled: library.state !== "ACTIVE",
            },
            {
              key: "owner",
              label: "交接负责人",
              disabled: library.state !== "ACTIVE",
            },
            { key: "recycle", label: "资料回收站", disabled: !hasPermission(library, "READ") },
            {
              key: library.state === "ARCHIVED" ? "activate" : "archive",
              label:
                library.state === "ARCHIVED" ? "恢复活动状态" : "归档为只读",
            },
            { key: "delete", label: "删除知识库", danger: true },
          ],
          onClick: ({ key }) => {
            if (key === "settings") {
              setSettingsVersion(library.version);
              form.setFieldsValue({
                name: library.name,
                description: library.description,
                quotaMiB: library.quotaBytes / 1048576,
                documentLimit: library.documentLimit || null,
              });
              setPanel("settings");
            } else if (key === "owner" || key === "recycle") setPanel(key);
            else lifecycle(key);
          },
        }}
      >
        <Button icon={<SettingOutlined aria-hidden />}>知识库设置</Button>
      </Dropdown>
      <Modal
        title="名称与容量"
        open={panel === "settings"}
        onCancel={() => setPanel(undefined)}
        confirmLoading={busy}
        okText="保存设置"
        onOk={async () => {
          let values;
          try {
            values = await form.validateFields();
          } catch {
            return;
          }
          await execute(
            () =>
              api(
                `/libraries/${library.id}/settings`,
                json("PUT", {
                  name: values.name.trim(),
                  description: values.description ?? "",
                  quotaBytes: Math.round(values.quotaMiB * 1048576),
                  documentLimit: values.documentLimit ?? 0,
                  version: settingsVersion,
                }),
              ),
            "知识库设置已保存",
          );
        }}
        destroyOnHidden
      >
        <Form form={form} layout="vertical">
          {capacity.isError && (
            <Alert type="warning" showIcon message="暂时无法读取配额用量" />
          )}
          <Form.Item
            label="名称"
            name="name"
            required
            rules={[libraryNameRule]}
          >
            <Input />
          </Form.Item>
          <Form.Item label="用途说明" name="description">
            <Input.TextArea maxLength={1000} rows={3} />
          </Form.Item>
          <Form.Item
            label="容量配额（MiB）"
            name="quotaMiB"
            rules={[{ required: true }]}
            extra={capacity.isSuccess
              ? `MiB · 已用 ${toMiB(capacity.data.usedBytes)}，预留 ${toMiB(capacity.data.reservedBytes)}，可用 ${toMiB(capacity.data.availableBytes)}`
              : `当前已用 ${toMiB(library.usedBytes)} MiB`}
          >
            <InputNumber
              min={0.001}
              max={10485760}
              precision={3}
              style={{ width: "100%" }}
            />
          </Form.Item>
          <Form.Item
            label="资料数量上限（份）"
            name="documentLimit"
            rules={[{ type: "integer", min: 1, max: 2147483647, message: "请输入 1 到 2147483647 之间的整数，或留空" }]}
            extra={
              <>
                {capacity.isSuccess && (
                  <div>
                    已入库 {capacity.data.usedDocuments}，预留 {capacity.data.reservedDocuments}，可用 {capacity.data.availableDocuments ?? "不限"}
                  </div>
                )}
                回收站中的资料继续占用配额，历史版本共用一份资料名额。
              </>
            }
          >
            <InputNumber min={1} max={2147483647} precision={0} placeholder="留空表示不限" style={{ width: "100%" }} />
          </Form.Item>
        </Form>
      </Modal>
      <Modal
        title="交接负责人"
        open={panel === "owner"}
        onCancel={() => setPanel(undefined)}
        confirmLoading={busy}
        okText="确认交接"
        onOk={() => {
          if (!target) {
            message.warning("请选择新负责人");
            return;
          }
          void execute(
            () =>
              api(
                `/libraries/${library.id}/owner`,
                json("POST", { userId: target, version: library.version }),
              ),
            "负责人已交接",
          );
        }}
        destroyOnHidden
      >
        <Alert
          type="warning"
          showIcon
          message="交接后你将成为编辑，新负责人可管理成员和知识库设置。文档单独授权继续生效。"
          className="content-alert"
        />
        <Select
          aria-label="新负责人"
          style={{ width: "100%" }}
          value={target}
          onChange={setTarget}
          placeholder="选择已启用的本库成员"
          options={members.data
            ?.filter(
              (member) => member.enabled && member.userId !== library.ownerId,
            )
            .map((member) => ({
              value: member.userId,
              label: `${member.displayName} / ${member.username}`,
            }))}
        />
      </Modal>
      <Modal
        title="资料回收站"
        open={panel === "recycle"}
        onCancel={() => setPanel(undefined)}
        footer={null}
        width={1000}
        destroyOnHidden
      >
        <Alert
          type="info"
          message="资料进入回收站后退出阅读和搜索。恢复期限和可恢复状态以服务器核对结果为准，恢复时保留原授权。"
          className="content-alert"
        />
        {recycled.isError && (
          <Alert type="error" message={(recycled.error as Error).message} />
        )}
        <PurgeHistory libraryId={library.id} onReceipt={id => setPurge({ id, receiptOnly: true })} />
        <Table
          rowKey="id"
          dataSource={recycled.isError ? undefined : recycled.data}
          loading={recycled.isLoading}
          scroll={{ x: 860 }}
          columns={[
            { title: "资料", dataIndex: "title", width: 180 },
            {
              title: "删除时间",
              width: 170,
              dataIndex: "deletedAt",
              render: (value) => new Date(value).toLocaleString("zh-CN"),
            },
            {
              title: "恢复期限",
              width: 180,
              render: (_, document) => <><div>{new Date(document.restoreUntil).toLocaleString("zh-CN")}</div><Tag>{document.restorable ? "可恢复" : library.state !== "ACTIVE" ? "知识库只读" : "已过恢复期"}</Tag></>,
            },
            {
              title: "操作",
              width: 280,
              render: (_, document) => (
                <div className="reader-actions"><RecycleReview documentId={document.id} onPurge={() => setPurge({ id: document.id, receiptOnly: false })} onChanged={async () => { await cache.invalidateQueries(); }} /><RetentionHold documentId={document.id} /><Button
                  type="link"
                  disabled={library.state !== "ACTIVE" || !document.restorable}
                  loading={busy}
                  onClick={() =>
                    execute(
                      () =>
                        api(
                          `/documents/${document.id}/restore`,
                          json("POST", { version: document.version }),
                        ),
                      "资料已恢复",
                      false,
                    )
                  }
                >
                  恢复资料
                </Button></div>
              ),
            },
          ]}
        />
      </Modal>
      {purge && <DocumentPurge key={`${purge.id}:${purge.receiptOnly}`} documentId={purge.id} receiptOnly={purge.receiptOnly}
        onClose={() => setPurge(undefined)} onChanged={async () => { await cache.invalidateQueries(); }} />}
    </>
  );
}
