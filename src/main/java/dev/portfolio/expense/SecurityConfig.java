package dev.portfolio.expense;

import jakarta.servlet.DispatcherType;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
class SecurityConfig {
    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http) throws Exception {
        // Keep Spring's CSRF protection because browsers can remember Basic credentials.
        return http.authorizeHttpRequests(auth -> auth
                .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                .requestMatchers("/api/**").authenticated()
                .anyRequest().denyAll())
            .addFilterAfter((request, response, chain) -> {
                var req = (jakarta.servlet.http.HttpServletRequest) request;
                var auth = SecurityContextHolder.getContext().getAuthentication();
                if (auth != null) {
                    boolean issue = "GET".equals(req.getMethod()) && "/api/csrf".equals(req.getServletPath());
                    var session = req.getSession(issue);
                    if (session != null) {
                        synchronized (session) {
                            Object owner = session.getAttribute("csrfOwner");
                            if (issue && owner == null) {
                                req.changeSessionId();
                                session.setAttribute("csrfOwner", auth.getName());
                            } else if ((issue || "POST".equals(req.getMethod())) && !auth.getName().equals(owner)) {
                                session.invalidate();
                                ((jakarta.servlet.http.HttpServletResponse) response).sendError(403);
                                return;
                            }
                        }
                    } else if ("POST".equals(req.getMethod())) {
                        ((jakarta.servlet.http.HttpServletResponse) response).sendError(403);
                        return;
                    }
                }
                chain.doFilter(request, response);
            }, BasicAuthenticationFilter.class)
            .httpBasic(Customizer.withDefaults())
            .build();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder() {
            @Override
            public boolean matches(CharSequence raw, String encoded) {
                return raw != null && raw.length() <= 72
                    && raw.toString().getBytes(StandardCharsets.UTF_8).length <= 72
                    && super.matches(raw, encoded);
            }
        };
    }

    @Bean
    InMemoryUserDetailsManager demoAccounts(Environment env, PasswordEncoder encoder) {
        if (!"127.0.0.1".equals(env.getProperty("server.address"))) {
            throw new IllegalStateException("This local demo requires server.address=127.0.0.1");
        }
        return new InMemoryUserDetailsManager(
            User.withUsername("alice").password(encoder.encode(password(env, "alice"))).roles("EMPLOYEE").build(),
            User.withUsername("bob").password(encoder.encode(password(env, "bob"))).roles("EMPLOYEE").build(),
            User.withUsername("manager2").password(encoder.encode(password(env, "manager2"))).roles("APPROVER").build(),
            User.withUsername("manager").password(encoder.encode(password(env, "manager"))).roles("APPROVER").build());
    }

    private String password(Environment env, String user) {
        String supplied = env.getProperty("expense.demo." + user + "-password");
        if (supplied != null && !supplied.isBlank()) {
            if (supplied.getBytes(StandardCharsets.UTF_8).length > 72) {
                throw new IllegalArgumentException("Demo password exceeds bcrypt limit");
            }
            return supplied;
        }
        String generated = UUID.randomUUID().toString();
        System.out.printf("Local demo account only (not production): %s / %s%n", user, generated);
        return generated;
    }
}
