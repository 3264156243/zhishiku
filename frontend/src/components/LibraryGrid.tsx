import { Button, Empty, Spin, Tag } from "antd";
import {
  BookOutlined,
  FolderOpenOutlined,
  PlusOutlined,
} from "@ant-design/icons";
import type { Library } from "../api";
import { hasPermission, libraryPermissionLabels } from "../permissions";

function permissionSummary(library: Library) {
  const permissions = Object.keys(libraryPermissionLabels).filter(key => hasPermission(library, key));
  const names = permissions.filter(key => key !== "READ").map(key => libraryPermissionLabels[key]);
  return {
    title: permissions.map(key => libraryPermissionLabels[key]).join("、"),
    label: names.length ? names.slice(0, 2).join(" · ") + (names.length > 2 ? ` +${names.length - 2}` : "") : "阅读",
  };
}

export default function LibraryGrid({
  data,
  loading,
  open,
  create,
}: {
  data: Library[];
  loading: boolean;
  open: (id: number) => void;
  create: () => void;
}) {
  if (loading) return <Spin />;
  if (!data.length)
    return (
      <div className="empty-panel">
        <FolderOpenOutlined aria-hidden />
        <h3>建立第一份共同知识</h3>
        <p>创建知识库，再邀请成员一起整理资料。</p>
        <Button
          type="primary"
          icon={<PlusOutlined aria-hidden />}
          onClick={create}
        >
          创建知识库
        </Button>
      </div>
    );
  return (
    <div className="library-grid">
      {data.map((library) => (
        <button
          key={library.id}
          className="library-card"
          onClick={() => open(library.id)}
        >
          <span className="library-icon">
            <BookOutlined aria-hidden />
          </span>
          <h3>{library.name}</h3>
          <p>{library.description || "尚未添加用途说明"}</p>
          <footer>
            <span>
              {library.libraryType === "DEPARTMENT" && library.departmentName && <Tag>{library.departmentName}</Tag>}
              {library.libraryType === "ENTERPRISE" && <Tag>企业共享</Tag>}
              <Tag title={permissionSummary(library).title}>{permissionSummary(library).label}</Tag>
              {library.state === "ARCHIVED" && <Tag color="gold">已归档</Tag>}
            </span>
            <span>打开知识库</span>
          </footer>
        </button>
      ))}
    </div>
  );
}
