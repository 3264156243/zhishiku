import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, App, Button, Input, Modal, Popconfirm, Space, Tag } from "antd";
import { api, json, type Library } from "../api";
import useDraftProtection from "./useDraftProtection";

type Entry={enabled:boolean;version:number;expiresAt:string|null};
export default function LibraryAccessEntry({library,open:controlledOpen,onClose,hideTrigger=false}:{library:Library;open?:boolean;onClose?:()=>void;hideTrigger?:boolean}) {
  const {message,modal}=App.useApp();
  const [localOpen,setOpen]=useState(false),[code,setCode]=useState(""),[busy,setBusy]=useState(false),[error,setError]=useState("");
  const open=controlledOpen??localOpen;
  useDraftProtection(!!code);
  const endpoint=`/libraries/${library.id}/access-entry`;
  const query=useQuery({queryKey:["access-entry",library.id],queryFn:({signal})=>api<Entry>(endpoint,{signal}),enabled:open,retry:false,gcTime:0,refetchInterval:open?5000:false});
  const data=query.isError?undefined:query.data;
  function close(){if(busy)return;const done=()=>{setOpen(false);onClose?.();setCode("");setError("");};if(code)modal.confirm({title:"申请码已妥善保存？",content:"关闭后无法再次读取完整申请码，需轮换生成新码。",okText:"已保存并关闭",cancelText:"继续查看",onOk:done});else done();}
  async function change(disable=false){if(!data)return;setBusy(true);setError("");try{if(disable){await api(endpoint+"/disable",json("POST",{version:data.version}));setCode("");}else{const result=await api<Entry&{code:string}>(endpoint,json("POST",{version:data.version}));setCode(result.code);}await query.refetch();message.success(disable?"申请入口已关闭":"已生成新的申请码");}catch(e){setError((e as Error).message);await query.refetch();}finally{setBusy(false);}}
  return <>{!hideTrigger&&<Button onClick={()=>setOpen(true)}>访问申请入口</Button>}<Modal title={`访问申请入口 · ${library.name}`} open={open} onCancel={close} footer={null} destroyOnHidden maskClosable={!busy&&!code}>
    <p className="muted">将申请码私下提供给需要访问的企业成员。申请码有效期30天，轮换不会删除已提交的待审批申请。</p>
    {query.isError&&<Alert showIcon type="error" message="入口状态读取失败，旧数据已隐藏" action={<Button onClick={()=>void query.refetch()}>重试</Button>}/>}
    {error&&<Alert showIcon type="error" message={error}/>}
    {data&&<><Space wrap><Tag>{data.enabled?"入口已开放":"入口已关闭"}</Tag>{data.expiresAt&&<span>有效至 {new Date(data.expiresAt).toLocaleString()}</span>}</Space><Space wrap style={{marginBlock:16}}><Popconfirm title={data.enabled?"轮换申请码？旧码将立即失效。":"生成访问申请码？"} onConfirm={()=>change()}><Button type="primary" disabled={busy||library.state!=="ACTIVE"}>{data.enabled?"轮换申请码":"生成申请码"}</Button></Popconfirm>{data.enabled&&<Popconfirm title="关闭申请入口？已有待审批记录仍保留。" onConfirm={()=>change(true)}><Button danger disabled={busy}>关闭入口</Button></Popconfirm>}</Space></>}
    {code&&!query.isError&&<><Alert showIcon type="warning" message="完整申请码仅本次显示，请妥善保存"/><Input.TextArea aria-label="本次申请码" readOnly value={code} autoComplete="off" rows={2} style={{marginBlock:12,overflowWrap:"anywhere"}}/><Button onClick={async()=>{try{await navigator.clipboard.writeText(code);message.success("申请码已复制");}catch{message.info("无法自动复制，请选中申请码手动复制");}}}>复制申请码</Button></>}
  </Modal></>;
}
