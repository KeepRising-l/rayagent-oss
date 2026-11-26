package cn.ray.domain.types.enums;

import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor
public enum DocumentStatus {
    PENDING("PENDING", "待解析"),
    PARSING("PARSING", "解析中"),
    READY("READY", "就绪"),
    FAILED("FAILED", "失败");
    
    private final String code;
    private final String desc;
}