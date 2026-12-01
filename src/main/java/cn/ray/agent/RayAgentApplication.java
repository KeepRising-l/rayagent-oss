package cn.ray.agent;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@MapperScan("cn.ray.agent.mapper")
public class RayAgentApplication {

    public static void main(String[] args) {
        SpringApplication.run(RayAgentApplication.class, args);
    }
}
