package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.organization.OrganizationImportService;
import java.io.IOException;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/admin/organization/import")
public class OrganizationImportController {
  private final OrganizationImportService service;
  private final AccountService accounts;

  public OrganizationImportController(OrganizationImportService service, AccountService accounts) {
    this.service = service;
    this.accounts = accounts;
  }

  @PostMapping("/{kind}/{action}")
  public Object process(
      Principal principal,
      @PathVariable String kind,
      @PathVariable String action,
      @RequestParam MultipartFile file,
      @RequestParam(required = false) String digest)
      throws IOException {
    accounts.requireAdmin(principal.getName());
    if (!action.equals("preview") && !action.equals("commit"))
      throw new ApiException(400, "不支持的导入操作");
    if (file.getSize() > OrganizationImportService.MAX_BYTES)
      throw new ApiException(400, "CSV不能超过256KiB");
    return service.process(
        principal.getName(), kind, file.getBytes(), action.equals("commit"), digest);
  }
}
