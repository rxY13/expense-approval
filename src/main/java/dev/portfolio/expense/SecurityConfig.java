package dev.portfolio.expense;

import jakarta.servlet.DispatcherType;
import java.util.UUID;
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
            .httpBasic(Customizer.withDefaults())
            .build();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    InMemoryUserDetailsManager demoAccounts(Environment env, PasswordEncoder encoder) {
        if (!"127.0.0.1".equals(env.getProperty("server.address"))) {
            throw new IllegalStateException("This local demo requires server.address=127.0.0.1");
        }
        return new InMemoryUserDetailsManager(
            User.withUsername("alice").password(encoder.encode(password(env, "alice"))).roles("EMPLOYEE").build(),
            User.withUsername("bob").password(encoder.encode(password(env, "bob"))).roles("EMPLOYEE").build(),
            User.withUsername("manager").password(encoder.encode(password(env, "manager"))).roles("APPROVER").build());
    }

    private String password(Environment env, String user) {
        String supplied = env.getProperty("expense.demo." + user + "-password");
        if (supplied != null && !supplied.isBlank()) {
            return supplied;
        }
        String generated = UUID.randomUUID().toString();
        System.out.printf("Local demo account only (not production): %s / %s%n", user, generated);
        return generated;
    }
}
