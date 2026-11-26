package cn.ray.runtime;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Ray-Agent 启动类
 */
@SpringBootApplication(scanBasePackages = "cn.ray")
@org.springframework.scheduling.annotation.EnableScheduling
public class RayAgentApplication {

    public static void main(String[] args) {
        SpringApplication.run(RayAgentApplication.class, args);
    }
}