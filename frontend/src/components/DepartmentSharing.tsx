import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Checkbox, Form, List, Modal, Popconfirm, Select, Space, Spin, Tag } from "antd";
import { ApartmentOutlined } from "@ant-design/icons";
import { api, ApiError, json, type Library } from "../api";

type Candidate = { id: number; code: string; name: string };
type Selection = {
  departmentId: number;
  role: "READER" | "EDITOR";
  canDownload: boolean;
  includeDescendants: boolean;
};
type Grant = Omit<Selection, "includeDescendants"> & Omit<Candidate, "id"> & { includeDescendants?: boolean };
type Directory = { version: number; writable: boolean; grants: Grant[] };
type Editor = { version: number; grant?: Grant };
type DepartmentOption = { value: number; label: string };

export default function DepartmentSharing({ library }: { library: Library }) {
  const { message, modal } = App.useApp();
  const cache = useQueryClient();
  const [open, setOpen] = useState(false);
  const [editor, setEditor] = useState<Editor>();
  const [search, setSearch] = useState("");
  const [selectedDepartment, setSelectedDepartment] = useState("");
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState("");
  const base = `/libraries/${library.id}/department-shares`;
  const directory = useQuery({
    queryKey: ["department-shares", library.id],
    queryFn: ({ signal }) => api<Directory>(base, { signal }),
    enabled: open,
    gcTime: 0,
    retry: false,
  });
  const data = directory.isError ? undefined : directory.data;
  const candidates = useQuery({
    queryKey: ["department-share-candidates", library.id, search.trim()],
    queryFn: ({ signal }) => api<Candidate[]>(base + "/candidates?q=" + encodeURIComponent(search.trim()), { signal }),
    enabled: open && !!editor && !editor.grant && !!data?.writable,
    gcTime: 0,
    retry: false,
  });

  function begin(grant?: Grant) {
    if (!data) return;
    setEditor({ version: data.version, grant });
    setFailure("");
    setSearch("");
    setSelectedDepartment(grant ? `${grant.name}（${grant.code}）` : "");
  }

  async function change(options: RequestInit, suffix = "") {
    setBusy(true);
    setFailure("");
    try {
      await api(base + suffix, options);
      setEditor(undefined);
      message.success(suffix ? "部门共享已撤销" : "部门共享已保存");
      await Promise.all([directory.refetch(), cache.invalidateQueries({ queryKey: ["libraries"] })]);
    } catch (error) {
      if (error instanceof ApiError && error.status === 409) {
        setEditor(undefined);
        setFailure("共享设置已有更新，请核对最新范围后重试。");
      } else {
        setFailure((error as Error).message);
      }
      await directory.refetch();
    } finally {
      setBusy(false);
    }
  }

  function save(values: Selection) {
    if (!editor || busy || !data?.writable) return;
    const options = json("PUT", {
      departmentId: values.departmentId,
      role: values.role,
      canDownload: values.canDownload === true,
      includeDescendants: values.includeDescendants === true,
      version: editor.version,
    });
    if (values.includeDescendants && !editor.grant?.includeDescendants) {
      modal.confirm({
        title: "共享给本部门及下级部门？",
        content: <span style={{ overflowWrap: "anywhere" }}>
          {selectedDepartment || "所选部门"}及其下级部门将获得
          {values.role === "EDITOR" ? "阅读与编辑权限" : "阅读权限"}
          {values.canDownload ? "，并允许下载原件。" : "。"}
        </span>,
        okText: "确认保存",
        cancelText: "返回编辑",
        autoFocusButton: "cancel",
        onOk: () => change(options),
      });
      return;
    }
    void change(options);
  }

  return <>
    <Button icon={<ApartmentOutlined aria-hidden />} onClick={() => setOpen(true)}>部门共享</Button>
    <Modal title="知识库部门共享" open={open} footer={null} width={650} destroyOnHidden
      closable={!busy} maskClosable={!busy}
      onCancel={() => { if (!busy) { setOpen(false); setEditor(undefined); setFailure(""); } }}>
      <Space direction="vertical" size={12} style={{ display: "flex", minWidth: 0 }}>
        <Alert showIcon type="info" message="按部门共享知识库"
          description="部门共享默认为仅本部门。个人成员授权优先，资料白名单仍需满足。" />
        {directory.isPending && <Spin aria-label="正在读取共享设置" />}
        {directory.isError && <Alert showIcon type="error" message="无法读取共享设置"
          description={(directory.error as Error).message}
          action={<Button onClick={() => void directory.refetch()}>刷新</Button>} />}
        {failure && <Alert showIcon type="error" message={failure} />}
        {data && <>
          {!data.writable && <Alert showIcon type="warning" message="当前知识库仅可查看共享设置" />}
          <List size="small" rowKey="departmentId" dataSource={data.grants}
            locale={{ emptyText: "尚未共享给部门" }}
            renderItem={grant => <List.Item>
              <Space direction="vertical" size={6} style={{ minWidth: 0 }}>
                <span style={{ overflowWrap: "anywhere" }}>{grant.name}（{grant.code}）</span>
                <Space wrap size={4}>
                  <Tag>{grant.role === "EDITOR" ? "阅读与编辑" : "阅读"}</Tag>
                  <Tag>{grant.canDownload ? "允许下载" : "禁止下载"}</Tag>
                  <Tag>{grant.includeDescendants ? "本部门及下级" : "仅本部门"}</Tag>
                  {data.writable && <>
                    <Button size="small" disabled={busy || !!editor} onClick={() => begin(grant)}>编辑</Button>
                    <Popconfirm title="撤销这个部门的共享权限？" okText="撤销" cancelText="取消"
                      description={grant.includeDescendants
                        ? "本部门及其下级部门将失去这项共享授权。"
                        : "员工的独立个人授权仍按原设置生效。"}
                      onConfirm={() => change({ method: "DELETE" }, `/${grant.departmentId}?version=${data.version}`)}>
                      <Button size="small" danger disabled={busy || !!editor}>撤销</Button>
                    </Popconfirm>
                  </>}
                </Space>
              </Space>
            </List.Item>}
          />
          {data.writable && !editor && <Button type="primary" disabled={busy}
            onClick={() => begin()}>添加部门</Button>}
          {data.writable && editor && <Form<Selection> layout="vertical" disabled={busy}
            initialValues={{ role: "READER", canDownload: false, includeDescendants: false, ...editor.grant }}
            onFinish={save}>
            <Form.Item name="departmentId" label="共享部门" rules={[{ required: true, message: "请选择部门" }]}>
              <Select<number, DepartmentOption> aria-label="共享部门" showSearch filterOption={false} onSearch={setSearch} disabled={!!editor.grant}
                onSelect={(_, option) => setSelectedDepartment(option.label)}
                placeholder="搜索部门名称或编码" loading={candidates.isFetching}
                notFoundContent={candidates.isError ? "部门目录读取失败" : "没有匹配的部门"}
                options={editor.grant ? [{
                  value: editor.grant.departmentId,
                  label: `${editor.grant.name}（${editor.grant.code}）`,
                }] : (candidates.isError ? [] : (candidates.data ?? []))
                  .filter(entry => !data.grants.some(grant => grant.departmentId === entry.id))
                  .map(entry => ({ value: entry.id, label: `${entry.name}（${entry.code}）` }))}
              />
            </Form.Item>
            <Form.Item name="role" label="部门权限预设" rules={[{ required: true }]}>
              <Select aria-label="部门权限预设" options={[
                { value: "READER", label: "阅读" },
                { value: "EDITOR", label: "阅读与编辑" },
              ]} />
            </Form.Item>
            <Form.Item name="canDownload" valuePropName="checked">
              <Checkbox>允许下载原件</Checkbox>
            </Form.Item>
            <Form.Item name="includeDescendants" valuePropName="checked"
              extra="下级部门按当前组织架构继承共享权限。">
              <Checkbox>包含下级部门</Checkbox>
            </Form.Item>
            <Space wrap>
              <Button type="primary" htmlType="submit" loading={busy}>保存共享</Button>
              <Button onClick={() => { setEditor(undefined); setFailure(""); }}>取消编辑</Button>
            </Space>
          </Form>}
        </>}
      </Space>
    </Modal>
  </>;
}
