import { Alert, App, Button, Drawer, Input, Popconfirm, Space, Spin, Table, Tabs, Tag, Typography } from "antd";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useEffect, useId, useState } from "react";
import { api, json } from "../api";
import "./RetentionHold.css";

export interface HoldState { active: boolean; version: number; reason?: string; changedBy?: string; changedAt?: string }
interface Event { id: number; action: string; actor: string; actorName: string; reason: string; holdVersion: number; createdAt: string }
interface History { items: Event[]; nextBefore: number | null }
const labels: Record<string,string>={HOLD_PLACED:"设置冻结",HOLD_RELEASED:"解除冻结",CLEANUP_BLOCKED:"拦截清理",PURGE_BLOCKED:"拦截永久删除"};

export default function RetentionHold({documentId,onChanged}:{documentId:number;onChanged?:()=>Promise<void>}){
  const {message,modal}=App.useApp();const cache=useQueryClient();
  const [open,setOpen]=useState(false),[tab,setTab]=useState("status"),[reason,setReason]=useState("");
  const [base,setBase]=useState<HoldState>(),[busy,setBusy]=useState(false),[cursors,setCursors]=useState<number[]>([]);
  const field=useId();const before=cursors.at(-1);
  const state=useQuery({queryKey:["retention-hold",documentId],queryFn:({signal})=>api<HoldState>(`/documents/${documentId}/retention-hold`,{signal}),enabled:open,retry:false,gcTime:0,refetchInterval:open?5000:false});
  const history=useQuery({queryKey:["retention-hold-history",documentId,before],queryFn:({signal})=>api<History>(`/documents/${documentId}/retention-hold/history${before?`?before=${before}`:""}`,{signal}),enabled:open&&tab==="history",retry:false,gcTime:0,refetchInterval:open&&tab==="history"?5000:false});
  const current=state.isError?undefined:state.data;
  const draft=base??current;const changed=!!(base&&current&&base.version!==current.version);
  useEffect(()=>{
    const dirty=open&&(!!reason.trim()||busy);
    window.dispatchEvent(new CustomEvent("knowledge-reader-dirty",{detail:{documentId,source:"retention-hold",dirty}}));
    const unload=(event:BeforeUnloadEvent)=>{if(dirty){event.preventDefault();event.returnValue="";}};
    window.addEventListener("beforeunload",unload);
    return()=>{window.removeEventListener("beforeunload",unload);window.dispatchEvent(new CustomEvent("knowledge-reader-dirty",{detail:{documentId,source:"retention-hold",dirty:false}}));};
  },[open,reason,busy,documentId]);
  function close(){
    if(busy)return;
    const done=()=>{setReason("");setBase(undefined);setOpen(false);};
    if(reason.trim())modal.confirm({title:"操作原因尚未提交，确定关闭？",zIndex:1800,okText:"放弃并关闭",cancelText:"继续填写",onOk:done});else done();
  }
  async function save(){
    if(!draft||!current||changed||busy||!reason.trim())return;
    setBusy(true);
    try{
      await api(`/documents/${documentId}/retention-hold`,json("POST",{version:draft.version,active:!draft.active,reason:reason.trim()}));
      message.success(draft.active?"保留冻结已解除":"保留冻结已设置");setReason("");setBase(undefined);
      window.dispatchEvent(new CustomEvent("knowledge-retention-hold-changed",{detail:{documentId}}));
      await cache.invalidateQueries({queryKey:["retention-hold",documentId]});
      await cache.invalidateQueries({queryKey:["retention-hold-history",documentId]});
      await onChanged?.();
    }catch(error){message.error((error as Error).message);await state.refetch();}
    finally{setBusy(false);}
  }
  return <>
    <Button onClick={()=>{setTab("status");setCursors([]);setBase(undefined);setReason("");setOpen(true);}}>保留冻结</Button>
    <Drawer title="文档保留冻结" open={open} onClose={close} width="min(720px, 100vw)" zIndex={1200} destroyOnHidden className="retention-hold-panel">
      {state.isError?<Alert type="error" showIcon message="冻结信息暂不可用，请核对当前权限及资料状态" action={<Button onClick={()=>void state.refetch()}>重试</Button>}/>:!current?<Spin/>:
        <Tabs activeKey={tab} onChange={setTab} items={[
          {key:"status",label:"冻结设置",children:<>
            <Tag color={current.active?"warning":"default"}>{current.active?"保留冻结中":"未冻结"}</Tag>
            {current.active&&<Alert showIcon type="warning" message="历史版本清理已被阻止" description={<div className="hold-reason">{current.reason}</div>} className="content-alert"/>}
            {current.changedAt&&<p className="muted">最近操作：{current.changedBy} · {new Date(current.changedAt).toLocaleString("zh-CN")}</p>}
            <p>冻结保护当前仍保留的原件和历史版本。正常阅读、修订和移入回收站继续按原权限执行。解除冻结需要填写原因，操作会记入审计。</p>
            {changed&&<Alert type="warning" message="冻结状态已被其他操作修改，请核对当前状态并重新填写" action={<Button onClick={()=>{setReason("");setBase(undefined);}}>按当前状态重新填写</Button>}/>}
            <label htmlFor={field}>{draft?.active?"解除冻结原因":"冻结原因"}</label>
            <Input.TextArea id={field} className="hold-reason-input" value={reason} disabled={busy||changed} maxLength={1000} showCount autoSize={{minRows:3,maxRows:7}} onChange={e=>{if(!base)setBase(current);setReason(e.target.value);}} placeholder="填写业务保留原因，勿填写无关个人信息"/>
            <Popconfirm zIndex={1600} title={draft?.active?"确认解除保留冻结？":"确认设置文档保留冻结？"} description={draft?.active?"解除后，有权限的成员可重新执行历史版本清理。":"冻结仅保护当前仍保留的资料，不能恢复已经清理的内容。"} okText={draft?.active?"确认解除":"确认冻结"} cancelText="继续核对" onConfirm={save} disabled={!reason.trim()||busy||changed}>
              <Button type="primary" danger={draft?.active} loading={busy} disabled={!reason.trim()||busy||changed}>{draft?.active?"解除保留冻结":"设置保留冻结"}</Button>
            </Popconfirm>
          </>},
          {key:"history",label:"操作记录",children:history.isError?<Alert type="error" message="操作记录暂不可用" action={<Button onClick={()=>void history.refetch()}>重试</Button>}/>:<>
            <Table<Event> rowKey="id" loading={history.isLoading} dataSource={history.data?.items} pagination={false} size="small" columns={[
              {title:"操作",dataIndex:"action",render:a=>labels[a]??a},
              {title:"操作人",dataIndex:"actorName"},
              {title:"原因",dataIndex:"reason",render:value=><Typography.Paragraph ellipsis={{rows:2,expandable:true,symbol:"展开"}}>{value}</Typography.Paragraph>},
              {title:"时间",dataIndex:"createdAt",render:value=><time>{new Date(value).toLocaleString("zh-CN")}</time>},
            ]}/>
            <Space className="hold-history-paging"><Button disabled={!before} onClick={()=>setCursors(cursors.slice(0,-1))}>上一页</Button><Button disabled={history.isError||!history.data?.nextBefore} onClick={()=>{if(history.data?.nextBefore)setCursors([...cursors,history.data.nextBefore]);}}>下一页</Button></Space>
          </>},
        ]}/>
      }
    </Drawer>
  </>;
}
