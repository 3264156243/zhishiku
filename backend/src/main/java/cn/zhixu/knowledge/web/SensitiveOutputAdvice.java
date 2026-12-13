package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.security.SensitiveOutput;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Set;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

@RestControllerAdvice(
    assignableTypes = {
      ConversationController.class,
      ContentController.class,
      RevisionController.class,
      DocumentShareController.class,
      NoteOrganizationController.class,
      NoteAttachmentController.class,
      NoteExportController.class,
      NoteWritingController.class,
      NoteSubmissionController.class,
      SearchController.class,
      HybridSearchController.class,
      PersonalSearchController.class
    })
@org.springframework.core.annotation.Order(0)
public class SensitiveOutputAdvice implements ResponseBodyAdvice<Object> {
  private static final Set<String> TEXT =
      Set.of(
          "title",
          "creatorName",
          "excerpt",
          "result",
          "reviewReason",
          "changeNote",
          "errorMessage",
          "question",
          "answer",
          "snippet",
          "filename",
          "content",
          "query",
          "label",
          "sheet",
          "authorName",
          "libraryName",
          "folderName",
          "displayName");
  private final SensitiveOutput policy;
  private final ObjectMapper mapper;

  public SensitiveOutputAdvice(SensitiveOutput policy, ObjectMapper mapper) {
    this.policy = policy;
    this.mapper = mapper;
  }

  @Override
  public boolean supports(
      MethodParameter method, Class<? extends HttpMessageConverter<?>> converter) {
    return policy.enabled()
        && (method.getContainingClass() != ContentController.class
            || Set.of(
                    "documents",
                    "read",
                    "search",
                    "notes",
                    "updateNote",
                    "noteHistory",
                    "noteRevision",
                    "restoreNote")
                .contains(method.getMethod().getName()));
  }

  @Override
  public Object beforeBodyWrite(
      Object body,
      MethodParameter method,
      MediaType media,
      Class<? extends HttpMessageConverter<?>> converter,
      ServerHttpRequest request,
      ServerHttpResponse response) {
    if (body == null) return null;
    var projection = policy.projection(request.getPrincipal().getName());
    response.getHeaders().setCacheControl("no-store");
    if (!projection.restricted()) return body;
    JsonNode tree = mapper.valueToTree(body);
    project(tree, projection);
    var type = method.getContainingClass();
    boolean notes =
        type == NoteOrganizationController.class
            || type == NoteWritingController.class
            || type == NoteSubmissionController.class
            || type == NoteExportController.class
            || type == NoteAttachmentController.class
            || type == ContentController.class
                && method.getMethod().getName().toLowerCase(java.util.Locale.ROOT).contains("note");
    if (notes) projection.record("NOTE_VIEW");
    else if (type == ConversationController.class) projection.record("CHAT_VIEW");
    else if (type == ContentController.class
        || type == RevisionController.class
        || type == DocumentShareController.class) projection.record("DOCUMENT_VIEW");
    else projection.record("SEARCH_VIEW");
    return tree;
  }

  private void project(JsonNode node, SensitiveOutput.Projection projection) {
    if (node instanceof ObjectNode object) {
      boolean note = object.has("restricted") && object.has("origin") && object.has("content");
      boolean masked = false;
      if (note) object.put("archiveRestricted", true);
      if (object.has("filename") && object.has("content")) object.put("originalRestricted", true);
      if (object.has("canDownload")) object.put("canDownload", false);
      for (var field : object.properties()) {
        var value = field.getValue();
        if (value.isTextual() && TEXT.contains(field.getKey())) {
          String result = projection.mask(value.textValue());
          if (!result.equals(value.textValue())) masked = true;
          object.put(field.getKey(), result);
        } else if (value.isTextual()
            && Set.of("locationsJson", "warningsJson").contains(field.getKey())) {
          try {
            JsonNode nested = mapper.readTree(value.textValue());
            if (nested.isContainerNode()) {
              projectNested(nested, projection);
              object.put(field.getKey(), mapper.writeValueAsString(nested));
            } else object.putNull(field.getKey());
          } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            object.putNull(field.getKey());
          }
        } else project(value, projection);
      }
      if (note && masked) object.put("masked", true);
    } else if (node.isArray()) node.forEach(item -> project(item, projection));
  }

  private void projectNested(JsonNode node, SensitiveOutput.Projection projection) {
    if (node instanceof ObjectNode object) {
      for (var field : object.properties()) {
        if (field.getValue().isTextual())
          object.put(field.getKey(), projection.mask(field.getValue().textValue()));
        else projectNested(field.getValue(), projection);
      }
    } else if (node instanceof com.fasterxml.jackson.databind.node.ArrayNode array) {
      for (int i = 0; i < array.size(); i++) {
        if (array.get(i).isTextual())
          array.set(i, array.textNode(projection.mask(array.get(i).textValue())));
        else projectNested(array.get(i), projection);
      }
    }
  }
}
