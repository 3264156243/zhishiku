package cn.zhixu.knowledge.identity;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

@Component
public class BootstrapAdmin implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    @Value("${knowledge.bootstrap.username:admin}") private String username;
    @Value("${knowledge.bootstrap.password:}") private String password;
    public BootstrapAdmin(JdbcTemplate jdbc,PasswordEncoder encoder) {this.jdbc=jdbc;this.encoder=encoder;}
    @Override public void run(ApplicationArguments args) {
        if(jdbc.queryForObject("SELECT COUNT(*) FROM app_user",Long.class)>0) return;
        if(password.isBlank()) return;
        PasswordRules.validate(password);
        jdbc.update("INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES (?,?,?,'ADMIN')",username,encoder.encode(password),"系统管理员");
    }
}
