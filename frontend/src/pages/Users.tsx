import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  App,
  Alert,
  Button,
  Form,
  Input,
  Modal,
  Popconfirm,
  Select,
  Space,
  Table,
  Tag,
} from "antd";
import { PlusOutlined } from "@ant-design/icons";
import { api, json } from "../api";
import type { Department, User } from "../api";
import { passwordLengthRule } from "../passwordPolicy";
import OrganizationImport from "../components/OrganizationImport";
import Offboarding from "../components/Offboarding";
import ScopedAuditAccess from "../components/ScopedAuditAccess";

export default function Users({ currentUserId }: { currentUserId: number }) {
  const { message } = App.useApp();
  const cache = useQueryClient();
  const [mode, setMode] = useState<"create" | "edit" | "password">();
  const [target, setTarget] = useState<User>();
  const [offboarding, setOffboarding] = useState<User>();
  const [auditTarget, setAuditTarget] = useState<User>();
  const [busy, setBusy] = useState(false);
  const [department, setDepartment] = useState<number>();
  const [form] = Form.useForm();
  const users = useQuery({
    queryKey: ["users"],
    queryFn: () => api<User[]>("/admin/users"),
  });
  const departments = useQuery({
    queryKey: ["departments"],
    queryFn: () => api<Department[]>("/admin/departments"),
  });
  function open(next: typeof mode, user?: User) {
    form.resetFields();
    setTarget(user);
    setMode(next);
    if (user)
      form.setFieldsValue({
        displayName: user.displayName,
        departmentId: user.departmentId,
      });
  }
  async function execute(action: () => Promise<unknown>, text: string) {
    setBusy(true);
    try {
      await action();
      await cache.invalidateQueries();
      message.success(text);
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      setBusy(false);
    }
  }
  async function save() {
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    await execute(
      async () => {
        if (mode === "create")
          await api(
            "/admin/users",
            json("POST", {
              ...values,
              departmentId: values.departmentId ?? null,
            }),
          );
        if (mode === "edit")
          await api(
            `/admin/users/${target!.id}`,
            json("PUT", {
              ...values,
              departmentId: values.departmentId ?? null,
              version: target!.profileVersion ?? 0,
            }),
          );
        if (mode === "password")
          await api(
            `/admin/users/${target!.id}/password`,
            json("POST", { newPassword: values.newPassword }),
          );
        setMode(undefined);
        form.resetFields();
      },
      mode === "password"
        ? "密码已重置，原会话已失效，成员下次登录须修改密码"
        : "账号已保存",
    );
  }
  return (
    <>
      {auditTarget && <ScopedAuditAccess key={auditTarget.id} user={auditTarget} close={() => setAuditTarget(undefined)} />}
      <div className="toolbar">
        <Space wrap>
          <Select
            allowClear
            placeholder="全部部门"
            style={{ width: 210 }}
            value={department}
            onChange={setDepartment}
            options={departments.data?.map((item) => ({
              value: item.id,
              label: item.name,
            }))}
          />
          <span className="muted">新账号使用普通成员权限</span>
        </Space>
        <Space wrap><OrganizationImport kind="members" /><Button
          type="primary"
          icon={<PlusOutlined aria-hidden />}
          onClick={() => open("create")}
        >
          创建账号
        </Button></Space>
      </div>
      {users.isError && (
        <Alert type="error" message={(users.error as Error).message} />
      )}
      <Table
        rowKey="id"
        dataSource={users.isError ? [] : users.data?.filter(
          (user) => !department || user.departmentId === department,
        )}
        loading={users.isLoading}
        scroll={{ x: 920 }}
        columns={[
          { title: "ID", dataIndex: "id", width: 65 },
          { title: "姓名", dataIndex: "displayName" },
          { title: "账号", dataIndex: "username" },
          {
            title: "部门",
            dataIndex: "departmentName",
            render: (value) => value ?? "未分配",
          },
          {
            title: "系统角色",
            dataIndex: "systemRole",
            render: (value) => (value === "ADMIN" ? "系统管理员" : "普通成员"),
          },
          {
            title: "状态",
            render: (_, user) => (
              <Space>
                <Tag color={user.enabled ? "green" : "default"}>
                  {user.enabled ? "正常" : "已停用"}
                </Tag>
                {user.mustChangePassword && <Tag color="gold">待改密</Tag>}
              </Space>
            ),
          },
          {
            title: "操作",
            width: 280,
            render: (_, user) => (
              <Space size={0} wrap>
                <Button type="link" onClick={() => open("edit", user)}>
                  编辑
                </Button>
                <Button type="link" onClick={() => setAuditTarget(user)}>审计权限</Button>
                {user.id !== currentUserId && (
                  <>
                    <Button type="link" onClick={() => setOffboarding(user)}>离职交接</Button>
                    <Button type="link" onClick={() => open("password", user)}>
                      重置密码
                    </Button>
                    <Popconfirm
                      title="撤销该账号的全部现有会话？"
                      onConfirm={() =>
                        execute(
                          () =>
                            api(`/admin/users/${user.id}/logout`, {
                              method: "POST",
                            }),
                          "已强制下线",
                        )
                      }
                    >
                      <Button type="link">下线</Button>
                    </Popconfirm>
                    <Popconfirm
                      title={
                        user.enabled
                          ? "停用该账号并撤销现有会话？"
                          : "启用该账号？"
                      }
                      onConfirm={() =>
                        execute(
                          () =>
                            api(
                              `/admin/users/${user.id}/enabled`,
                              json("PATCH", { enabled: !user.enabled }),
                            ),
                          "账号状态已更新",
                        )
                      }
                    >
                      <Button type="link" danger={user.enabled}>
                        {user.enabled ? "停用" : "启用"}
                      </Button>
                    </Popconfirm>
                  </>
                )}
              </Space>
            ),
          },
        ]}
      />
      {offboarding && <Offboarding key={offboarding.id} source={offboarding} users={users.data ?? []} onClose={() => setOffboarding(undefined)} />}
      <Modal
        title={
          mode === "create"
            ? "创建企业账号"
            : mode === "edit"
              ? "编辑账号"
              : "重置成员密码"
        }
        open={!!mode}
        onCancel={() => setMode(undefined)}
        onOk={save}
        confirmLoading={busy}
        okText={mode === "password" ? "重置并下线" : "保存账号"}
        destroyOnHidden
      >
        {mode === "password" && (
          <Alert
            className="content-alert"
            type="warning"
            showIcon
            message={`将撤销 ${target?.displayName} 的全部会话，并要求下次登录修改密码。`}
          />
        )}
        <Form form={form} layout="vertical">
          {mode !== "password" && (
            <>
              <Form.Item
                label="姓名"
                name="displayName"
                rules={[{ required: true, whitespace: true }, { max: 100 }]}
              >
                <Input maxLength={100} />
              </Form.Item>
              {mode === "create" && (
                <Form.Item
                  label="账号"
                  name="username"
                  rules={[
                    { required: true },
                    {
                      pattern: /^[a-zA-Z0-9_.-]{3,64}$/,
                      message: "请输入3至64位字母、数字或_.-",
                    },
                  ]}
                >
                  <Input autoComplete="off" />
                </Form.Item>
              )}
              <Form.Item label="所属部门" name="departmentId">
                <Select
                  allowClear
                  placeholder="选择部门"
                  options={departments.data?.map((item) => ({
                    value: item.id,
                    label: item.name,
                  }))}
                />
              </Form.Item>
            </>
          )}
          {mode !== "edit" && (
            <Form.Item
              label={mode === "password" ? "临时密码" : "初始密码"}
              name={mode === "password" ? "newPassword" : "password"}
              rules={[{ required: true }, passwordLengthRule]}
              extra="至少8个字符。"
            >
              <Input.Password autoComplete="new-password" />
            </Form.Item>
          )}
        </Form>
      </Modal>
    </>
  );
}
