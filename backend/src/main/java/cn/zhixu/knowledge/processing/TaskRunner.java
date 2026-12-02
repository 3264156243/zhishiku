package cn.zhixu.knowledge.processing;

import cn.zhixu.knowledge.storage.LocalObjectStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="knowledge.tasks.enabled",havingValue="true",matchIfMissing=true)
public class TaskRunner {
    private final TaskService tasks;
    private final ParserClient parser;
    private final LocalObjectStore storage;

    public TaskRunner(TaskService tasks,ParserClient parser,LocalObjectStore storage) { this.tasks=tasks;this.parser=parser;this.storage=storage; }

    @Scheduled(fixedDelayString="${knowledge.tasks.poll-interval-ms:1000}")
    public void process() {
        if(!parser.configured())return;
        TaskService.Lease lease=tasks.claim();
        if(lease==null)return;
        try { tasks.succeed(lease,parser.parse(storage.path(lease.objectKey()),lease.format(),()->tasks.active(lease))); }
        catch(ParserClient.Failure failure) { tasks.fail(lease,failure); }
        catch(RuntimeException failure) { tasks.fail(lease,new ParserClient.Failure("PROCESSING_FAILED","任务处理异常，将按策略重试",true)); }
    }
}
