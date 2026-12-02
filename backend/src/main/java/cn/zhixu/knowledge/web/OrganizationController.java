package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.organization.OrganizationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/departments")
public class OrganizationController {
    public record DepartmentInput(@NotBlank @Size(max = 32) String code,
        @NotBlank @Size(max = 100) String name, Long parentId, @PositiveOrZero long version) {}

    private final OrganizationService organization;

    public OrganizationController(OrganizationService organization) {
        this.organization = organization;
    }

    @GetMapping
    public Object list(Principal principal) {
        return organization.list(principal.getName());
    }

    @PostMapping
    public void create(Principal principal, @Valid @RequestBody DepartmentInput input) {
        organization.save(principal.getName(), null, input.code(), input.name(), input.parentId(), 0);
    }

    @PutMapping("/{id}")
    public void update(Principal principal, @PathVariable long id, @Valid @RequestBody DepartmentInput input) {
        organization.save(principal.getName(), id, input.code(), input.name(), input.parentId(), input.version());
    }

    @DeleteMapping("/{id}")
    public void delete(Principal principal, @PathVariable long id, @RequestParam long version) {
        organization.delete(principal.getName(), id, version);
    }
}
