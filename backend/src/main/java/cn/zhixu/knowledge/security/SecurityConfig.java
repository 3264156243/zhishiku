package cn.zhixu.knowledge.security;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.common.ApiException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.http.HttpMethod;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
public class SecurityConfig {
    @Bean PasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(12); }
    @Bean UserDetailsService userDetailsService(JdbcTemplate jdbc) {
        return username -> {
            var users=jdbc.query("SELECT username,password_hash,system_role,enabled FROM app_user WHERE username=?",(r,i)->User.withUsername(r.getString(1)).password(r.getString(2)).roles(r.getString(3)).disabled(!r.getBoolean(4)).build(),username);
            if(users.isEmpty()) throw new UsernameNotFoundException("Authentication failed");
            return users.getFirst();
        };
    }
    @Bean SecurityFilterChain security(HttpSecurity http,AccountService accounts,AuditService audit,
                                      @Value("${knowledge.login.attempts-per-minute:15}") int attempts) throws Exception {
        http.authorizeHttpRequests(a -> a.requestMatchers("/api/auth/csrf","/api/auth/login","/actuator/health").permitAll().anyRequest().authenticated());
        http.exceptionHandling(e -> e.authenticationEntryPoint((q,s,x)->json(s,401,"请先登录"))
            .accessDeniedHandler((q,s,x)->json(s,403,"无权操作或安全令牌已失效，请刷新后重试")));
        http.formLogin(f -> f.loginProcessingUrl("/api/auth/login")
            .successHandler((q,s,a)->{q.getSession().setAttribute("accountVersion",accounts.require(a.getName()).authVersion());q.getSession().setAttribute("accountName",a.getName());audit.record(a.getName(),"LOGIN_SUCCEEDED","SESSION","current");s.setContentType("application/json;charset=UTF-8");s.getWriter().write("{\"ok\":true}");})
            .failureHandler((q,s,e)->{audit.record("anonymous","LOGIN_FAILED","SESSION","login");json(s,401,"账号或密码错误");}));
        http.logout(l -> l.logoutRequestMatcher(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST,"/api/auth/logout"))
            .invalidateHttpSession(true).clearAuthentication(true).deleteCookies("JSESSIONID")
            .logoutSuccessHandler((q,s,a)->{if(a!=null)audit.record(a.getName(),"LOGOUT","SESSION","current");s.setStatus(204);}));
        http.headers(h -> h.contentSecurityPolicy(c -> c.policyDirectives("default-src 'self'; frame-ancestors 'none'; object-src 'none'; base-uri 'self'"))
            .frameOptions(f -> f.deny()));
        http.addFilterBefore(new LoginThrottle(attempts),UsernamePasswordAuthenticationFilter.class);
        http.addFilterAfter(new ActiveAccountFilter(accounts),UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
    static void json(HttpServletResponse s,int status,String message) throws IOException {
        s.setStatus(status);s.setContentType("application/json;charset=UTF-8");s.getWriter().write("{\"message\":\""+message+"\"}");
    }
    static class ActiveAccountFilter extends OncePerRequestFilter {
        private final AccountService accounts;
        ActiveAccountFilter(AccountService a){accounts=a;}
        @Override protected void doFilterInternal(HttpServletRequest q,HttpServletResponse s,FilterChain chain) throws IOException,ServletException {
            var authentication=SecurityContextHolder.getContext().getAuthentication();
            if(authentication!=null && authentication.isAuthenticated() && !(authentication instanceof AnonymousAuthenticationToken)) {
                try{
                    var account=accounts.require(authentication.getName());
                    var session=q.getSession(false);
                    if(session==null || !Long.valueOf(account.authVersion()).equals(session.getAttribute("accountVersion")))throw new ApiException(401,"会话已失效");
                    String path=q.getRequestURI().substring(q.getContextPath().length());
                    if(account.mustChangePassword() && !java.util.Set.of("/api/auth/me","/api/auth/csrf","/api/auth/password","/api/auth/logout","/api/system").contains(path)){
                        json(s,403,"请先修改初始或重置的密码");
                        return;
                    }
                }catch(ApiException e){
                    SecurityContextHolder.clearContext(); var session=q.getSession(false);if(session!=null)session.invalidate();json(s,401,"请重新登录");return;
                }
            }
            chain.doFilter(q,s);
        }
    }
    static class LoginThrottle extends OncePerRequestFilter {
        record Window(long minute,int count){}
        private final ConcurrentHashMap<String,Window> counters=new ConcurrentHashMap<>();
        private final int max;
        LoginThrottle(int max){this.max=max;}
        @Override protected void doFilterInternal(HttpServletRequest q,HttpServletResponse s,FilterChain chain)throws IOException,ServletException {
            if(q.getMethod().equals("POST") && q.getServletPath().equals("/api/auth/login")){
                long minute=System.currentTimeMillis()/60000;
                counters.entrySet().removeIf(e->e.getValue().minute()<minute);
                var window=counters.compute(q.getRemoteAddr(),(k,w)->new Window(minute,w==null||w.minute()!=minute?1:w.count()+1));
                if(window.count()>max){s.setHeader("Retry-After","60");json(s,429,"登录请求过于频繁，请稍后重试");return;}
            }
            chain.doFilter(q,s);
        }
    }
}
