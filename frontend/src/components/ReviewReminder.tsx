import { Alert, App, Button, Popconfirm, Space, Tooltip } from "antd";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import { api, json } from "../api";

interface Info { version: number; recipients: number; lastSentAt?: string; nextAllowedAt?: string; canRemind: boolean }
interface Receipt { sent: boolean; lastSentAt: string; nextAllowedAt: string; recipients: number }

export default function ReviewReminder({ id, revision=0 }: { id: number; revision?: number }) {
  const { message } = App.useApp();
  const cache = useQueryClient();
  const [busy, setBusy] = useState(false);
  const query=useQuery({queryKey:["review-reminder",id,revision],queryFn:({signal})=>api<Info>(`/documents/${id}/review-reminder?revision=${revision}`,{signal}),retry:false,gcTime:0,refetchInterval:5000});
  const info=query.isError?undefined:query.data;
  async function send(){
    if(!info||busy)return;
    setBusy(true);
    try{
      const receipt=await api<Receipt>(`/documents/${id}/review-reminder?revision=${revision}`,json("POST",{version:info.version}));
      if(receipt.sent)message.success(`已提醒当前 ${receipt.recipients} 位可审核成员`);
      else message.info("24小时内已发送过提醒，请等待审核处理");
    }catch(error){message.error((error as Error).message);}
    finally{await cache.invalidateQueries({queryKey:["review-reminder",id,revision]});await cache.invalidateQueries({queryKey:["workspace-signals"]});setBusy(false);}
  }
  if(query.isError)return <Alert type="warning" message="催办状态暂不可用，请刷新后核对资料状态和权限" action={<Button size="small" onClick={()=>void query.refetch()}>刷新</Button>} />;
  const reason=!info?"正在核对审核状态":info.recipients===0?"当前没有其他有权审核的成员":!info.canRemind?`下次可催办：${new Date(info.nextAllowedAt!).toLocaleString("zh-CN")}`:undefined;
  return <Space wrap size={8}>
    <Tooltip title={reason}><span><Popconfirm title="提醒当前有权审核的成员？" description="同一资料或修订24小时内最多发送一次站内催办；提醒不会改变审核状态。" okText="确认催办" cancelText="返回" onConfirm={send} disabled={!info?.canRemind||busy}>
      <Button disabled={!info?.canRemind||busy} loading={busy}>催办审核</Button>
    </Popconfirm></span></Tooltip>
    {info?.lastSentAt&&<span className="muted">上次催办：{new Date(info.lastSentAt).toLocaleString("zh-CN")}</span>}
  </Space>;
}
