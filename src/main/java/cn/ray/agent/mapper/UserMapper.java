package cn.ray.agent.mapper;

import cn.ray.agent.entity.SysUser;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;

@Mapper
public interface UserMapper {

    SysUser findById(@Param("id") Long id);

    SysUser findByAccount(@Param("account") String account);

    SysUser findLlmConfigById(@Param("id") Long id);

    int updateLlmConfig(@Param("id") Long id,
                        @Param("baseUrl") String baseUrl,
                        @Param("apiKey") String apiKey,
                        @Param("model") String model);

    int insertToken(@Param("tokenHash") String tokenHash,
                    @Param("userId") Long userId,
                    @Param("expiresAt") LocalDateTime expiresAt);

    Long findValidUserIdByTokenHash(@Param("tokenHash") String tokenHash,
                                    @Param("now") LocalDateTime now);

    int deleteToken(@Param("tokenHash") String tokenHash);
}
