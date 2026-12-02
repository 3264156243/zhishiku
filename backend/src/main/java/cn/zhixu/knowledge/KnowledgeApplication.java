package cn.zhixu.knowledge;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@org.springframework.scheduling.annotation.EnableScheduling
public class KnowledgeApplication {
    public static void main(String[] args) { SpringApplication.run(KnowledgeApplication.class, args); }
}
