import { App, Alert, Form, Input, Modal } from "antd";
import { useState } from "react";
import { api, json } from "../api";
import { passwordLengthRule } from "../passwordPolicy";

export default function AccountSecurity({
  open,
  required,
  onClose,
}: {
  open: boolean;
  required: boolean;
  onClose: () => void;
}) {
  const { message } = App.useApp();
  const [form] = Form.useForm();
  const [saving, setSaving] = useState(false);
  return (
    <Modal
      title={required ? "请设置你的新密码" : "账号安全"}
      open={open}
      closable={!required}
      maskClosable={!required}
      keyboard={!required}
      onCancel={onClose}
      onOk={() => form.submit()}
      confirmLoading={saving}
      okText="修改密码并重新登录"
      destroyOnHidden
    >
      {required && (
        <Alert
          type="warning"
          showIcon
          message="请修改初始或重置的密码，完成后可继续使用工作空间。"
          className="content-alert"
        />
      )}
      <Form
        form={form}
        layout="vertical"
        onFinish={async (values) => {
          setSaving(true);
          try {
            await api("/auth/password", json("POST", values));
            form.resetFields();
            onClose();
            window.dispatchEvent(new Event("session-expired"));
            message.success("密码已修改，请重新登录");
          } catch (error) {
            message.error((error as Error).message);
          } finally {
            setSaving(false);
          }
        }}
      >
        <Form.Item
          label="当前密码"
          name="currentPassword"
          rules={[{ required: true }]}
        >
          <Input.Password autoComplete="current-password" />
        </Form.Item>
        <Form.Item
          label="新密码"
          name="newPassword"
          rules={[{ required: true }, passwordLengthRule]}
          extra="至少8个字符，且不能使用最近五次密码。"
        >
          <Input.Password autoComplete="new-password" />
        </Form.Item>
        <Form.Item
          label="确认新密码"
          name="confirmation"
          dependencies={["newPassword"]}
          rules={[
            { required: true },
            ({ getFieldValue }) => ({
              validator(_, value) {
                return value === getFieldValue("newPassword")
                  ? Promise.resolve()
                  : Promise.reject(new Error("两次输入的密码不一致"));
              },
            }),
          ]}
        >
          <Input.Password autoComplete="new-password" />
        </Form.Item>
      </Form>
    </Modal>
  );
}
