import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Drawer, Empty, List, Popconfirm } from "antd";
import { StarOutlined, StarFilled } from "@ant-design/icons";
import { api } from "../api";

interface Favorite { documentId: number; title: string; libraryName: string }
const options = { refetchInterval: 5000, refetchOnWindowFocus: "always" as const, gcTime: 0, retry: false };
function useFavorites() { return useQuery({ queryKey: ["personal-favorites"], queryFn: ({ signal }) => api<Favorite[]>("/search/favorites", { signal }), ...options }); }

export function FavoriteButton({ id, title }: { id: number; title: string }) {
  const favorites = useFavorites(), cache = useQueryClient(), { message } = App.useApp();
  const [busy, setBusy] = useState(false);
  const selected = !favorites.isError && favorites.data?.some(item => item.documentId === id);
  return <Button aria-label={`${selected ? "取消收藏" : "收藏"}：${title}`} icon={selected ? <StarFilled aria-hidden /> : <StarOutlined aria-hidden />}
    loading={busy} onClick={async () => {
      setBusy(true);
      try { await api(`/search/favorites/${id}`, { method: selected ? "DELETE" : "PUT" }); await cache.invalidateQueries({ queryKey: ["personal-favorites"] }); message.success(selected ? "已取消收藏" : "已收藏资料"); }
      catch (e) { message.error((e as Error).message); }
      finally { setBusy(false); }
    }}>{selected ? "已收藏" : "收藏"}</Button>;
}

export default function PersonalSearch({ read }: { read: (id: number) => void }) {
  const { message } = App.useApp(), cache = useQueryClient();
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const favorites = useFavorites();
  async function remove(url: string, key: string) {
    setBusy(true);
    try { await api(url, { method: "DELETE" }); await cache.invalidateQueries({ queryKey: [key] }); }
    catch(e) { message.error((e as Error).message); }
    finally { setBusy(false); }
  }
  return <section className="personal-search" aria-label="个人收藏">
    <Button icon={<StarOutlined aria-hidden />} onClick={() => setOpen(true)}>我的收藏</Button>
    <Drawer title="我的收藏" open={open} onClose={() => setOpen(false)} width="min(560px, 100vw)" destroyOnHidden>
        <div className="personal-search-heading"><p className="muted">最多200份。仅显示当前有权阅读的已发布资料，收藏不会增加权限。</p>
          <Popconfirm title="清空自己的全部收藏（含当前无权查看的收藏）？" onConfirm={() => remove("/search/favorites", "personal-favorites")}><Button size="small" disabled={busy}>清空收藏</Button></Popconfirm></div>
        {favorites.isError ? <Alert type="error" message="收藏读取失败，旧资料已隐藏" action={<Button onClick={() => void favorites.refetch()}>重试收藏</Button>} />
          : <List loading={favorites.isLoading} dataSource={favorites.data ?? []} locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无当前可读的收藏" /> }}
            pagination={{ pageSize: 5, hideOnSinglePage: true, size: "small" }} renderItem={item => <List.Item actions={[
              <Button key="remove" size="small" disabled={busy} aria-label={`移除收藏：${item.title}`} onClick={() => void remove(`/search/favorites/${item.documentId}`, "personal-favorites")}>移除</Button>]}>
              <div><Button type="link" className="personal-search-link" aria-label={`查看收藏：${item.title}`} onClick={() => { setOpen(false); read(item.documentId); }}>{item.title}</Button><div className="muted">{item.libraryName}</div></div>
            </List.Item>} />}
    </Drawer>
  </section>;
}
