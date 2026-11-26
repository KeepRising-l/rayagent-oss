package cn.ray.runtime.trigger.http.memory;

import cn.ray.application.agent.memory.MemoryRepository;
import cn.ray.application.agent.memory.MemoryService;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.domain.types.result.Result;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/memory")
@RequiredArgsConstructor
public class MemoryController {
    private final MemoryService memories;
    public record WriteRequest(String content) {}

    @GetMapping
    public Result<List<MemoryRepository.Entry>> list(HttpServletRequest request) {
        return Result.success(memories.list(AuthAttributes.currentUserId(request, null)));
    }

    @PostMapping
    public Result<MemoryRepository.Entry> save(@RequestBody WriteRequest body, HttpServletRequest request) {
        return Result.success(memories.save(AuthAttributes.currentUserId(request, null), body.content(), null));
    }

    @PutMapping("/{id}")
    public Result<Boolean> update(@PathVariable long id, @RequestBody WriteRequest body, HttpServletRequest request) {
        return memories.update(AuthAttributes.currentUserId(request, null), id, body.content())
                ? Result.success(true) : Result.fail(404, "记忆不存在");
    }

    @DeleteMapping("/{id}")
    public Result<Boolean> delete(@PathVariable long id, HttpServletRequest request) {
        return memories.delete(AuthAttributes.currentUserId(request, null), id)
                ? Result.success(true) : Result.fail(404, "记忆不存在");
    }

    @GetMapping(value = "/MEMORY.md", produces = "text/markdown;charset=UTF-8")
    public String markdown(HttpServletRequest request) {
        return memories.markdown(AuthAttributes.currentUserId(request, null));
    }
}
