import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  App,
  Alert,
  Button,
  Empty,
  Form,
  Input,
  Modal,
  Popconfirm,
  Select,
  Space,
  Table,
  Tree,
} from "antd";
import { PlusOutlined } from "@ant-design/icons";
import { api, json } from "../api";
import type { Department } from "../api";
import DirectorySync from "../components/DirectorySync";
import OrganizationImport from "../components/OrganizationImport";
interface DepartmentNode {
  key: number;
  title: string;
  children: DepartmentNode[];
}

export default function Organization() {
  const { message } = App.useApp();
  const cache = useQueryClient();
  const departments = useQuery({
    queryKey: ["departments"],
    queryFn: () => api<Department[]>("/admin/departments"),
  });
  const [editing, setEditing] = useState<Department | null>();
  const [busy, setBusy] = useState(false);
  const [form] = Form.useForm();
  const nodes = new Map<number, DepartmentNode>();
  for (const item of departments.data ?? [])
    nodes.set(item.id, {
      key: item.id,
      title: `${item.name}（${item.memberCount}人）`,
      children: [],
    });
  const roots: DepartmentNode[] = [];
  for (const item of departments.data ?? []) {
    const node = nodes.get(item.id)!;
    const parent = item.parentId ? nodes.get(item.parentId) : undefined;
    if (parent) parent.children.push(node);
    else roots.push(node);
  }
  function open(item: Department | null) {
    setEditing(item);
    form.setFieldsValue(
      item ?? { code: "", name: "", parentId: null, version: 0 },
    );
  }
  async function save() {
    try {
      const value = await form.validateFields();
      setBusy(true);
      await api(
        editing ? `/admin/departments/${editing.id}` : "/admin/departments",
        json(editing ? "PUT" : "POST", {
          ...value,
          version: editing?.version ?? 0,
          parentId: value.parentId ?? null,
        }),
      );
      await cache.invalidateQueries({ queryKey: ["departments"] });
      setEditing(undefined);
      message.success("部门已保存");
    } catch (error) {
      if (error instanceof Error) message.error(error.message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <>
      <div className="toolbar">
        <p className="muted">维护部门层级，人员归属在账号管理中设置。</p>
        <Space wrap><DirectorySync /><OrganizationImport kind="departments" /><Button
          type="primary"
          icon={<PlusOutlined aria-hidden />}
          onClick={() => open(null)}
        >
          新建部门
        </Button></Space>
      </div>
      {departments.isError && (
        <Alert type="error" message={(departments.error as Error).message} />
      )}
      <div className="organization-layout">
        <section className="organization-tree">
          <h2>组织架构</h2>
          {roots.length ? (
            <Tree
              treeData={roots}
              defaultExpandAll
              key={JSON.stringify(
                departments.data?.map((d) => [d.id, d.parentId]),
              )}
            />
          ) : (
            <Empty description="尚未建立部门" />
          )}
        </section>
        <Table
          rowKey="id"
          loading={departments.isLoading}
          dataSource={departments.data}
          scroll={{ x: 600 }}
          columns={[
            { title: "部门", dataIndex: "name" },
            { title: "编码", dataIndex: "code" },
            { title: "成员数", dataIndex: "memberCount" },
            {
              title: "操作",
              render: (_, department) => (
                <Space>
                  <Button type="link" onClick={() => open(department)}>
                    编辑
                  </Button>
                  <Popconfirm
                    title="删除这个空部门？"
                    onConfirm={async () => {
                      try {
                        await api(
                          `/admin/departments/${department.id}?version=${department.version}`,
                          { method: "DELETE" },
                        );
                        await cache.invalidateQueries({
                          queryKey: ["departments"],
                        });
                        message.success("部门已删除");
                      } catch (error) {
                        message.error((error as Error).message);
                      }
                    }}
                  >
                    <Button type="link" danger>
                      删除
                    </Button>
                  </Popconfirm>
                </Space>
              ),
            },
          ]}
        />
      </div>
      <Modal
        title={editing ? "编辑部门" : "新建部门"}
        open={editing !== undefined}
        onCancel={() => setEditing(undefined)}
        onOk={save}
        confirmLoading={busy}
        okText="保存部门"
        destroyOnHidden
      >
        <Form form={form} layout="vertical">
          <Form.Item
            label="部门名称"
            name="name"
            rules={[{ required: true, whitespace: true }, { max: 100 }]}
          >
            <Input maxLength={100} />
          </Form.Item>
          <Form.Item
            label="部门编码"
            name="code"
            rules={[
              { required: true },
              {
                pattern: /^[A-Za-z0-9_-]{1,32}$/,
                message: "请输入1至32位字母、数字、下划线或短横线",
              },
            ]}
          >
            <Input />
          </Form.Item>
          <Form.Item label="上级部门" name="parentId">
            <Select
              allowClear
              placeholder="无上级，作为顶级部门"
              options={(departments.data ?? [])
                .filter((d) => d.id !== editing?.id)
                .map((d) => ({ value: d.id, label: `${d.name} / ${d.code}` }))}
            />
          </Form.Item>
        </Form>
      </Modal>
    </>
  );
}
