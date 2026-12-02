import { useEffect, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  App,
  Button,
  Checkbox,
  Collapse,
  Empty,
  Form,
  Input,
  List,
  Modal,
  Select,
  Space,
  Tag,
} from "antd";
import { KeyOutlined, PlusOutlined, ReloadOutlined } from "@ant-design/icons";
import { api, json } from "../api";
import type { Library } from "../api";
import "./ApiCredentials.css";

type Credential = {
  id: string;
  name: string;
  maskedKey: string;
  scopes: string[];
  libraryIds: number[];
  state: string;
  version: number;
  expiresAt: string;
  createdAt: string;
  lastUsedAt: string | null;
};
type Issued = { credential: Credential; secret: string };
type Draft = {
  name: string;
  scopes: string[];
  libraryIds: number[];
  expiresAt: string;
};
const scopes: Record<string, string> = {
  LIBRARY_READ: "查看知识库",
  DOCUMENT_READ: "读取文档",
  SEARCH: "检索资料",
  DOCUMENT_UPLOAD: "上传资料",
  DOCUMENT_SUBMIT: "提交资料审核",
  DOCUMENT_REVIEW: "审核资料",
  DOCUMENT_PUBLISH: "直接发布本人草稿",
  KNOWLEDGE_ASK: "知识库问答",
};
const states: Record<string, string> = {
  ACTIVE: "有效",
  REVOKED: "已撤销",
  EXPIRED: "已到期",
  INVALIDATED: "账号安全状态已变更",
};
const time = (value: string | null) =>
  value
    ? new Date(value).toLocaleString("zh-CN", { hour12: false })
    : "尚未使用";
const localTime = (value: Date) =>
  new Date(value.getTime() - value.getTimezoneOffset() * 60000)
    .toISOString()
    .slice(0, 16);

export default function ApiCredentials({
  libraries,
  onDirtyChange,
}: {
  libraries: Library[];
  onDirtyChange: (dirty: boolean) => void;
}) {
  const { message, modal } = App.useApp();
  const [form] = Form.useForm<Draft>();
  const [editing, setEditing] = useState<Credential | "new" | null>(null);
  const [issued, setIssued] = useState<Issued | null>(null);
  const [dirty, setDirty] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const records = useQuery({
    queryKey: ["api-credentials"],
    queryFn: () => api<Credential[]>("/api-credentials"),
    refetchInterval: 10000,
    retry: false,
  });
  useEffect(() => {
    onDirtyChange(dirty || !!issued);
    const leave = (event: BeforeUnloadEvent) => {
      if (dirty || issued) {
        event.preventDefault();
        event.returnValue = "";
      }
    };
    window.addEventListener("beforeunload", leave);
    return () => {
      onDirtyChange(false);
      window.removeEventListener("beforeunload", leave);
    };
  }, [dirty, issued, onDirtyChange]);
  const names = new Map(libraries.map((library) => [library.id, library.name]));
  function open(value: Credential | "new") {
    setError("");
    setDirty(false);
    setEditing(value);
    form.setFieldsValue(
      value === "new"
        ? {
            name: "",
            scopes: [],
            libraryIds: [],
            expiresAt: localTime(new Date(Date.now() + 30 * 86400000)),
          }
        : {
            name: value.name,
            scopes: value.scopes,
            libraryIds: value.libraryIds,
            expiresAt: localTime(new Date(value.expiresAt)),
          },
    );
  }
  function close() {
    if (busy) return;
    if (dirty)
      modal.confirm({
        title: "放弃尚未保存的凭据设置？",
        okText: "放弃修改",
        cancelText: "继续编辑",
        onOk: () => {
          setEditing(null);
          setDirty(false);
        },
      });
    else setEditing(null);
  }
  async function save(values: Draft) {
    if (!editing || records.isError) return;
    setBusy(true);
    setError("");
    try {
      const body = {
        ...values,
        expiresAt: new Date(values.expiresAt).toISOString(),
        ...(editing === "new" ? {} : { version: editing.version }),
      };
      const result = await api<Issued>(
        editing === "new"
          ? "/api-credentials"
          : `/api-credentials/${editing.id}/rotate`,
        json("POST", body),
      );
      setEditing(null);
      setDirty(false);
      setIssued(result);
      await records.refetch();
    } catch (failure) {
      setError((failure as Error).message);
    } finally {
      setBusy(false);
    }
  }
  function revoke(value: Credential) {
    modal.confirm({
      title: `撤销“${value.name}”的API访问？`,
      content: "相关集成将在下一次请求时失去访问权限。",
      okText: "撤销凭据",
      cancelText: "取消",
      okButtonProps: { danger: true },
      onOk: async () => {
        try {
          await api(
            `/api-credentials/${value.id}/revoke`,
            json("POST", { version: value.version }),
          );
          await records.refetch();
          message.success("凭据已撤销");
        } catch (failure) {
          message.error((failure as Error).message);
          await records.refetch();
        }
      },
    });
  }
  return (
    <section className="api-credentials-page" aria-label="API凭据管理">
      <div className="api-credentials-heading">
        <div>
          <h2>
            <KeyOutlined aria-hidden /> 应用访问凭据
          </h2>
          <p className="muted">
            为企业应用选择可访问的知识库和操作，并设置到期时间。
          </p>
        </div>
        <Space wrap>
          <Button
            icon={<ReloadOutlined aria-hidden />}
            onClick={() => void records.refetch()}
          >
            刷新凭据
          </Button>
          <Button
            type="primary"
            icon={<PlusOutlined aria-hidden />}
            disabled={records.isError}
            onClick={() => open("new")}
          >
            创建凭据
          </Button>
        </Space>
      </div>
      <Alert
        type="info"
        showIcon
        message="凭据持续受当前账号权限约束"
        description="每份凭据最多选择20个知识库。账号停用、密码或登录安全状态变更后，关联凭据失效。每份凭据每自然分钟最多60次请求。"
      />
      {records.isError ? (
        <Alert
          type="error"
          showIcon
          message="凭据读取失败，旧记录已隐藏"
          description={(records.error as Error).message}
          action={
            <Button onClick={() => void records.refetch()}>重试读取凭据</Button>
          }
        />
      ) : (
        <List
          className="api-credential-records"
          loading={records.isLoading}
          dataSource={records.data ?? []}
          locale={{ emptyText: <Empty description="尚未创建 API 凭据" /> }}
          renderItem={(value) => (
            <List.Item key={value.id}>
              <article>
                <div className="api-credential-title">
                  <h2>{value.name}</h2>
                  <Tag color={value.state === "ACTIVE" ? "green" : "default"}>
                    {states[value.state] ?? value.state}
                  </Tag>
                </div>
                <p className="api-credential-mask">{value.maskedKey}</p>
                <Space wrap>
                  {value.scopes.map((scope) => (
                    <Tag key={scope}>{scopes[scope] ?? scope}</Tag>
                  ))}
                </Space>
                <p>
                  知识库{" "}
                  {value.libraryIds
                    .map((id) => names.get(id) ?? `不可访问的知识库（${id}）`)
                    .join("、")}
                </p>
                <p className="muted">
                  到期 {time(value.expiresAt)}　最近使用{" "}
                  {time(value.lastUsedAt)}
                </p>
                {value.state === "ACTIVE" && (
                  <Space wrap>
                    <Button onClick={() => open(value)}>轮换密钥</Button>
                    <Button danger onClick={() => revoke(value)}>
                      撤销凭据
                    </Button>
                  </Space>
                )}
              </article>
            </List.Item>
          )}
        />
      )}
      <Collapse
        items={[
          {
            key: "guide",
            label: "接口接入说明",
            children: (
              <div className="api-credential-guide">
                <p>
                  将密钥保存在集成服务的私密配置中，通过 Authorization
                  请求头发送 Bearer 凭据。按所选操作范围调用 V1 接口。
                </p>
                <ul>
                  <li>
                    <code>GET /api/open/v1/libraries</code>{" "}
                    查看凭据范围内的知识库
                  </li>
                  <li>
                    <code>
                      GET /api/open/v1/libraries/库ID/documents?size=20
                    </code>{" "}
                    查看文档，使用 nextBefore 继续翻页
                  </li>
                  <li>
                    <code>
                      GET /api/open/v1/libraries/库ID/documents/文档ID
                    </code>{" "}
                    读取当前可访问正文与版本
                  </li>
                  <li>
                    <code>
                      GET /api/open/v1/search?libraryId=库ID&amp;q=搜索词
                    </code>{" "}
                    检索已发布且生效的资料
                  </li>
                  <li>
                    <code>POST /api/open/v1/libraries/库ID/documents</code>{" "}
                    上传一个 file 文件，资料进入草稿，Office、PDF 和图片进入解析队列
                  </li>
                  <li>
                    <code>POST /api/open/v1/libraries/库ID/documents/文档ID/transition</code>{" "}
                    携带 version 和 action，支持 submit、approve、reject、publish；审核需由其他有审核权限的账号执行
                  </li>
                  <li>
                    <code>POST /api/open/v1/libraries/库ID/conversations</code>{" "}
                    创建问答会话。使用同一凭据读取会话或通过会话地址的 /turns 路径提交问题
                  </li>
                </ul>
                <p>问答创建和提问使用 UUID 格式的 Idempotency-Key。提问需携带会话当前版本。</p>
                <p>
                  资料写入时提供8至128位的 Idempotency-Key，请使用字母、数字或 ._:-。
                  相同凭据重试时沿用原标识和完整内容，可获得原操作结果。状态操作使用读取到的资料版本。
                  上传、提交审核、审核和直接发布权限分别选择，并受当前知识库权限约束。
                </p>
                <p>
                  直接发布需选择 DOCUMENT_PUBLISH，仅能发布本账号创建的草稿，并同时具备知识库编辑和发布权限；知识库须启用直接发布模式。
                  独立审核模式下仍由另一位有审核权限的成员批准。
                </p>
                <p>
                  完整参数、错误码与兼容规则见项目接口文档。调用成功与凭据变更会记录审计。
                </p>
              </div>
            ),
          },
        ]}
      />
      <Modal
        open={!!editing}
        title={editing === "new" ? "创建 API 凭据" : "轮换 API 密钥"}
        onCancel={close}
        onOk={() => form.submit()}
        confirmLoading={busy}
        closable={!busy}
        maskClosable={false}
        okText={editing === "new" ? "创建并显示密钥" : "轮换并显示新密钥"}
        cancelText="取消"
        okButtonProps={{ disabled: records.isError }}
        destroyOnHidden
      >
        {error && <Alert type="error" showIcon message={error} />}
        {records.isError ? (
          <Alert type="error" message="凭据读取失败，请恢复读取后继续操作" />
        ) : (
          <Form
            form={form}
            layout="vertical"
            onValuesChange={() => setDirty(true)}
            onFinish={save}
            preserve
          >
            {editing && editing !== "new" && (
              <Alert
                type="warning"
                showIcon
                message="轮换成功后旧密钥立即失效"
                description="轮换时可保留或缩小原有作用域，延长到期时间。请同步更新使用此密钥的集成服务。"
              />
            )}
            <Form.Item
              name="name"
              label="凭据名称"
              rules={[{ required: true, whitespace: true }, { max: 100 }]}
            >
              <Input
                maxLength={100}
                placeholder="例如 企业检索服务"
                autoComplete="off"
              />
            </Form.Item>
            <Form.Item
              name="libraryIds"
              label="允许访问的知识库"
              rules={[{ required: true, type: "array", min: 1, max: 20 }]}
            >
              <Select
                mode="multiple"
                aria-label="允许访问的知识库"
                optionFilterProp="label"
                options={libraries
                  .filter(
                    (library) =>
                      editing === "new" ||
                      !editing ||
                      editing.libraryIds.includes(library.id),
                  )
                  .map((library) => ({
                    value: library.id,
                    label: library.name,
                  }))}
              />
            </Form.Item>
            <Form.Item
              name="scopes"
              label="允许的操作"
              rules={[{ required: true, type: "array", min: 1 }]}
            >
              <Checkbox.Group
                options={Object.entries(scopes)
                  .filter(
                    ([key]) =>
                      editing === "new" ||
                      !editing ||
                      editing.scopes.includes(key),
                  )
                  .map(([value, label]) => ({ value, label }))}
              />
            </Form.Item>
            <Form.Item
              name="expiresAt"
              label="到期时间"
              extra="使用当前浏览器时区，服务端校验有效期为1分钟至365天。"
              rules={[{ required: true }]}
            >
              <Input type="datetime-local" />
            </Form.Item>
          </Form>
        )}
      </Modal>
      <Modal
        title="保存本次生成的密钥"
        open={!!issued}
        maskClosable={false}
        closable={false}
        footer={
          <Button
            type="primary"
            onClick={() =>
              modal.confirm({
                title: "已安全保存密钥？",
                content: "关闭后只能查看掩码，需要重新获取时请轮换密钥。",
                okText: "已保存并关闭",
                cancelText: "继续查看",
                onOk: () => setIssued(null),
              })
            }
          >
            已保存，关闭窗口
          </Button>
        }
      >
        <Alert
          type="warning"
          showIcon
          message="完整密钥仅在本窗口展示一次"
          description="请存入集成服务的私密配置，避免发到聊天、截图或工单中。"
        />
        <Input.TextArea
          aria-label="本次生成的完整密钥"
          readOnly
          value={issued?.secret ?? ""}
          rows={3}
          autoComplete="off"
          spellCheck={false}
        />
        <Button
          onClick={async () => {
            try {
              await navigator.clipboard.writeText(issued!.secret);
              message.success("密钥已复制，请妥善保存");
            } catch {
              message.error("复制失败，请手动选择并保存密钥");
            }
          }}
        >
          复制密钥
        </Button>
      </Modal>
    </section>
  );
}
