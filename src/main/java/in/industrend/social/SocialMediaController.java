package in.industrend.social;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/social")
class SocialMediaController {
  record GenerateRequest(String prompt, String caption) {}
  record PublishRequest(String caption) {}
  private final SocialMediaService service;
  private final AdminAuthorizer auth;

  SocialMediaController(SocialMediaService service, AdminAuthorizer auth) { this.service = service; this.auth = auth; }

  @PostMapping(value = "/images", consumes = MediaType.APPLICATION_JSON_VALUE)
  SocialMediaService.Post generate(@RequestBody GenerateRequest body, HttpServletRequest request) {
    return service.create(body.prompt(), body.caption(), List.of(), auth.require(request.getCookies()));
  }

  @PostMapping(value = "/images", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  SocialMediaService.Post generateWithReferences(
      @RequestPart(value = "prompt", required = false) String prompt,
      @RequestPart(value = "caption", required = false) String caption,
      @RequestPart(value = "references", required = false) List<MultipartFile> references,
      HttpServletRequest request) throws IOException {
    var files = references == null ? List.<SocialMediaService.Reference>of() : references.stream()
        .map(file -> {
          try { return new SocialMediaService.Reference(file.getBytes(), file.getContentType()); }
          catch (IOException error) { throw new IllegalArgumentException("A reference image could not be read"); }
        }).toList();
    return service.create(prompt, caption, files, auth.require(request.getCookies()));
  }

  @PostMapping(value = "/images/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  SocialMediaService.Post upload(@RequestPart("image") MultipartFile image,
      @RequestPart(value = "caption", required = false) String caption,
      HttpServletRequest request) throws IOException {
    return service.upload(image.getBytes(), image.getContentType(), caption, auth.require(request.getCookies()));
  }

  @GetMapping("/images/{id}")
  SocialMediaService.Post status(@PathVariable UUID id, HttpServletRequest request) { auth.require(request.getCookies()); return service.get(id); }

  @GetMapping("/images/{id}/content")
  ResponseEntity<byte[]> content(@PathVariable UUID id, HttpServletRequest request) {
    auth.require(request.getCookies());
    return ResponseEntity.ok().contentType(MediaType.parseMediaType(service.imageContentType(id))).cacheControl(CacheControl.noStore()).body(service.image(id));
  }

  @PostMapping("/images/{id}/review")
  SocialMediaService.Post review(@PathVariable UUID id, HttpServletRequest request) { auth.require(request.getCookies()); return service.review(id); }

  @PostMapping("/images/{id}/publish")
  SocialMediaService.Post publish(@PathVariable UUID id, @RequestBody PublishRequest body, HttpServletRequest request) { auth.require(request.getCookies()); return service.publish(id, body.caption()); }
}
