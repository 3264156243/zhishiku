package cn.zhixu.knowledge.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.junit.jupiter.api.Assertions.*;

class LoginThrottleTest {
    @Test void thresholdRejectsFurtherAttempts()throws Exception{
        var filter=new SecurityConfig.LoginThrottle(2);
        for(int i=0;i<3;i++){
            var request=new MockHttpServletRequest("POST","/api/auth/login");request.setServletPath("/api/auth/login");request.setRemoteAddr("127.0.0.1");
            var response=new MockHttpServletResponse();filter.doFilter(request,response,(q,s)->s.getWriter().write("allowed"));
            assertEquals(i<2?200:429,response.getStatus());
            if(i==2)assertEquals("60",response.getHeader("Retry-After"));
        }
    }
    @Test void untrustedForwardedHeadersCannotEvadeLimit()throws Exception{
        var filter=new SecurityConfig.LoginThrottle(1);
        for(int i=0;i<2;i++){
            var request=new MockHttpServletRequest("POST","/api/auth/login");request.setServletPath("/api/auth/login");request.setRemoteAddr("127.0.0.1");request.addHeader("X-Forwarded-For","10.0.0."+i);
            var response=new MockHttpServletResponse();filter.doFilter(request,response,(q,s)->{});
            assertEquals(i==0?200:429,response.getStatus());
        }
    }
}
