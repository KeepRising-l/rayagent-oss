package cn.ray.agent.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Bm25TermEntity {
    private Long chunkId;
    private Long userId;
    private String term;
    private Integer tf;
}
