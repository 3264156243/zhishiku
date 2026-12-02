import {
  App,
  Button,
  Form,
  Input,
  List,
  Modal,
  Popconfirm,
  Select,
  Space,
  Tag,
} from "antd";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import { api, json } from "../api";

export interface Folder {
  id: number;
  parentId: number | null;
  name: string;
  version: number;
}
export interface LibraryTag {
  id: number;
  name: string;
  version: number;
}
export function folderOptions(folders: Folder[]) {
  const index = new Map(folders.map((folder) => [folder.id, folder]));
  return folders.map((folder) => {
    const names = [folder.name];
    let parent = folder.parentId;
    const visited = new Set([folder.id]);
    while (parent && index.has(parent) && !visited.has(parent)) {
      visited.add(parent);
      const current = index.get(parent)!;
      names.unshift(current.name);
      parent = current.parentId;
    }
    return { value: folder.id, label: names.join(" / ") };
  });
}
export function LibraryClassification({ libraryId }: { libraryId: number }) {
  const { message } = App.useApp();
  const cache = useQueryClient();
  const [open, setOpen] = useState(false);
  const [editing, setEditing] = useState<Folder | LibraryTag>();
  const [kind, setKind] = useState<"folders" | "tags">("folders");
  const [form] = Form.useForm();
  const folders = useQuery({
    queryKey: ["folders", libraryId],
    queryFn: () => api<Folder[]>(`/libraries/${libraryId}/folders`),
  });
  const tags = useQuery({
    queryKey: ["tags", libraryId],
    queryFn: () => api<LibraryTag[]>(`/libraries/${libraryId}/tags`),
  });
  const [busy, setBusy] = useState(false);
  function edit(type: "folders" | "tags", item?: Folder | LibraryTag) {
    setKind(type);
    setEditing(item);
    form.setFieldsValue({
      name: item?.name ?? "",
      parentId: item && "parentId" in item ? item.parentId : null,
    });
  }
  async function remove(type: string, item: Folder | LibraryTag) {
    try {
      await api(
        `/libraries/${libraryId}/${type}/${item.id}?version=${item.version}`,
        { method: "DELETE" },
      );
      await cache.invalidateQueries();
      message.success("已删除");
    } catch (failure) {
      message.error((failure as Error).message);
    }
  }
  return (
    <>
      <Button
        onClick={() => {
          setOpen(true);
          edit("folders");
        }}
      >
        管理目录与标签
      </Button>
      <Modal
        title="目录与标签"
        open={open}
        onCancel={() => setOpen(false)}
        footer={null}
        width={750}
        destroyOnHidden
      >
        <Space wrap>
          <Button disabled={busy} onClick={() => edit("folders")}>
            新建目录
          </Button>
          <Button disabled={busy} onClick={() => edit("tags")}>
            新建标签
          </Button>
        </Space>
        <Form
          form={form}
          disabled={busy}
          layout="vertical"
          onFinish={async (values) => {
            setBusy(true);
            try {
              await api(
                `/libraries/${libraryId}/${kind}${editing ? `/${editing.id}` : ""}`,
                json(editing ? "PUT" : "POST", {
                  ...values,
                  parentId: values.parentId ?? null,
                  version: editing?.version ?? 0,
                }),
              );
              await cache.invalidateQueries();
              edit(kind);
              message.success("已保存");
            } catch (failure) {
              message.error((failure as Error).message);
            } finally {
              setBusy(false);
            }
          }}
        >
          <Form.Item
            label={kind === "folders" ? "目录名称" : "标签名称"}
            name="name"
            rules={[{ required: true }]}
          >
            <Input maxLength={kind === "folders" ? 100 : 50} />
          </Form.Item>
          {kind === "folders" && (
            <Form.Item label="上级目录" name="parentId">
              <Select
                allowClear
                placeholder="根目录"
                options={folderOptions(folders.data ?? []).filter(
                  (option) => option.value !== editing?.id,
                )}
              />
            </Form.Item>
          )}
          <Button type="primary" htmlType="submit" loading={busy}>
            {editing
              ? "保存修改"
              : kind === "folders"
                ? "创建目录"
                : "创建标签"}
          </Button>
        </Form>
        <List
          header="目录"
          dataSource={folders.data}
          loading={folders.isLoading}
          locale={{ emptyText: "还没有目录" }}
          renderItem={(item) => (
            <List.Item
              actions={[
                <Button
                  key="edit"
                  type="text"
                  disabled={busy}
                  onClick={() => edit("folders", item)}
                >
                  编辑
                </Button>,
                <Popconfirm
                  key="delete"
                  title="删除此空目录？"
                  onConfirm={() => remove("folders", item)}
                >
                  <Button type="text" danger>
                    删除
                  </Button>
                </Popconfirm>,
              ]}
            >
              {
                folderOptions(folders.data ?? []).find(
                  (option) => option.value === item.id,
                )?.label
              }
            </List.Item>
          )}
        />
        <List
          header="标签"
          dataSource={tags.data}
          loading={tags.isLoading}
          locale={{ emptyText: "还没有标签" }}
          renderItem={(item) => (
            <List.Item
              actions={[
                <Button
                  key="edit"
                  type="text"
                  disabled={busy}
                  onClick={() => edit("tags", item)}
                >
                  编辑
                </Button>,
                <Popconfirm
                  key="delete"
                  title="删除标签并移除资料上的关联？"
                  onConfirm={() => remove("tags", item)}
                >
                  <Button type="text" danger>
                    删除
                  </Button>
                </Popconfirm>,
              ]}
            >
              <Tag>{item.name}</Tag>
            </List.Item>
          )}
        />
      </Modal>
    </>
  );
}

export function DocumentClassification({
  documentId,
  libraryId,
  onChanged,
}: {
  documentId: number;
  libraryId: number;
  onChanged: () => Promise<void>;
}) {
  const { message } = App.useApp();
  const [open, setOpen] = useState(false);
  const [version, setVersion] = useState(0);
  const [form] = Form.useForm();
  const [busy, setBusy] = useState(false);
  const folders = useQuery({
    queryKey: ["folders", libraryId],
    queryFn: () => api<Folder[]>(`/libraries/${libraryId}/folders`),
  });
  const tags = useQuery({
    queryKey: ["tags", libraryId],
    queryFn: () => api<LibraryTag[]>(`/libraries/${libraryId}/tags`),
  });
  return (
    <>
      <Button
        onClick={async () => {
          try {
            const data = await api<{
              folderId: number | null;
              tagIds: number[];
              version: number;
            }>(`/documents/${documentId}/organization`);
            form.setFieldsValue(data);
            setVersion(data.version);
            setOpen(true);
          } catch (failure) {
            message.error((failure as Error).message);
          }
        }}
      >
        整理目录与标签
      </Button>
      <Modal
        title="整理资料"
        open={open}
        onCancel={() => setOpen(false)}
        okText="保存整理"
        confirmLoading={busy}
        onOk={() => form.submit()}
        destroyOnHidden
      >
        <Form
          form={form}
          disabled={busy}
          layout="vertical"
          onFinish={async (values) => {
            setBusy(true);
            try {
              await api(
                `/documents/${documentId}/organization`,
                json("PUT", {
                  folderId: values.folderId ?? null,
                  tagIds: values.tagIds ?? [],
                  version,
                }),
              );
              await onChanged();
              setOpen(false);
              message.success("资料归类已保存");
            } catch (failure) {
              message.error((failure as Error).message);
            } finally {
              setBusy(false);
            }
          }}
        >
          <Form.Item label="所属目录" name="folderId">
            <Select
              allowClear
              placeholder="根目录"
              options={folderOptions(folders.data ?? [])}
            />
          </Form.Item>
          <Form.Item label="资料标签" name="tagIds">
            <Select
              mode="multiple"
              maxCount={20}
              options={(tags.data ?? []).map((tag) => ({
                value: tag.id,
                label: tag.name,
              }))}
            />
          </Form.Item>
        </Form>
      </Modal>
    </>
  );
}
