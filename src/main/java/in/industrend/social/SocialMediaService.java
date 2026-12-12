package in.industrend.social;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
class SocialMediaService {
  record Post(UUID id,String prompt,String caption,String status,String errorMessage,String facebookPostId,boolean imageReady) {}
  record Reference(byte[] bytes,String contentType) {}
  private final JdbcClient jdbc; private final ConfigClient config; private final ObjectMapper json;
  private final HttpClient http=HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(15)).build();
  SocialMediaService(JdbcClient jdbc,ConfigClient config,ObjectMapper json){this.jdbc=jdbc;this.config=config;this.json=json;}

  Post create(String prompt,String caption,List<Reference> references,UUID admin){
    if((prompt==null||prompt.trim().isEmpty())&&references.isEmpty())throw new IllegalArgumentException("Add an image description or at least one reference image");
    if(prompt!=null&&!prompt.trim().isEmpty()&&(prompt.trim().length()<10||prompt.length()>2000))throw new IllegalArgumentException("Describe the image in 10 to 2,000 characters");
    if(references.size()>4)throw new IllegalArgumentException("Use up to 4 reference images with the selected FLUX model");
    for(var reference:references){
      if(reference.bytes()==null||reference.bytes().length==0)throw new IllegalArgumentException("Each reference image must contain data");
      if(reference.bytes().length>5*1024*1024)throw new IllegalArgumentException("Each reference image must be 5 MB or smaller");
      if(reference.contentType()==null||!java.util.Set.of("image/jpeg","image/png","image/webp").contains(reference.contentType()))throw new IllegalArgumentException("Only JPEG, PNG and WebP reference images are supported");
    }
    var normalizedPrompt=(prompt==null||prompt.trim().isEmpty())?"Create a new high-quality image using the supplied reference images while preserving the important subject and details.":prompt.trim();
    var id=UUID.randomUUID();
    jdbc.sql("insert into industrendindia.social_media_posts(social_post_id,prompt,caption,provider,status,created_by) values(:id,:p,:c,'fal','GENERATING',:a)").param("id",id).param("p",normalizedPrompt).param("c",caption==null?"":caption.trim()).param("a",admin).update();
    CompletableFuture.runAsync(()->generate(id,normalizedPrompt,references)); return get(id);
  }

  Post upload(byte[] bytes,String contentType,String caption,UUID admin){
    if(bytes==null||bytes.length==0)throw new IllegalArgumentException("Choose an image to upload");
    if(bytes.length>5*1024*1024)throw new IllegalArgumentException("The image must be 5 MB or smaller");
    if(contentType==null||!java.util.Set.of("image/jpeg","image/png","image/webp").contains(contentType))throw new IllegalArgumentException("Only JPEG, PNG and WebP images are supported");
    var id=UUID.randomUUID();
    jdbc.sql("insert into industrendindia.social_media_posts(social_post_id,prompt,caption,provider,status,image_bytes,image_content_type,created_by) values(:id,'Uploaded image',:c,'upload','GENERATED',:b,:t,:a)").param("id",id).param("c",caption==null?"":caption.trim()).param("b",bytes).param("t",contentType).param("a",admin).update();
    return get(id);
  }

  void generate(UUID id,String prompt,List<Reference> references){
    try{
      var key=config.required("social.fal.api_key");
      var model=config.get("social.fal.model","fal-ai/flux-2/flash");
      var editModel=config.get("social.fal.edit_model","fal-ai/flux-2/flash/edit");
      var input=new LinkedHashMap<String,Object>();
      input.put("prompt",expandPrompt(prompt));
      input.put("image_size",config.get("social.fal.image_size","square_hd"));
      input.put("output_format",config.get("social.fal.output_format","jpeg"));
      input.put("limit_generations",true);
      if(!references.isEmpty()) input.put("image_urls",references.stream().map(reference->"data:"+reference.contentType()+";base64,"+Base64.getEncoder().encodeToString(reference.bytes())).toList());
      var selectedModel=references.isEmpty()?model:editModel;
      var body=json.writeValueAsString(input);
      var request=HttpRequest.newBuilder(URI.create("https://queue.fal.run/"+selectedModel)).timeout(java.time.Duration.ofMinutes(3)).header("Authorization","Key "+key).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
      var response=http.send(request,HttpResponse.BodyHandlers.ofString());
      if(response.statusCode()/100!=2)throw new IllegalStateException("fal.ai returned HTTP "+response.statusCode()+": "+providerError(response.body()));
      var queued=json.readTree(response.body()); var statusUrl=queued.path("status_url").asText(); var resultUrl=queued.path("response_url").asText();
      if(statusUrl.isBlank()||resultUrl.isBlank())throw new IllegalStateException("fal.ai did not return queue URLs");
      var result=waitForFalResult(statusUrl,resultUrl,key);
      var image=result.path("images").path(0); var imageUrl=image.path("url").asText();
      if(imageUrl.isBlank())throw new IllegalStateException("fal.ai returned no image");
      byte[] imageBytes=imageUrl.startsWith("data:")?decodeDataUri(imageUrl):download(imageUrl);
      if(imageBytes.length>10*1024*1024)throw new IllegalStateException("Generated image is larger than the 10 MB limit");
      var mime=image.path("content_type").asText("image/jpeg");
      jdbc.sql("update industrendindia.social_media_posts set image_bytes=:b,image_content_type=:t,model=:m,provider='fal',status='GENERATED',updated_at=clock_timestamp() where social_post_id=:id").param("b",imageBytes).param("t",mime).param("m",selectedModel).param("id",id).update();
    }catch(Exception e){jdbc.sql("update industrendindia.social_media_posts set status='FAILED',error_message=:e,updated_at=clock_timestamp() where social_post_id=:id").param("e",safe(e.getMessage())).param("id",id).update();}
  }

  private JsonNode waitForFalResult(String statusUrl,String resultUrl,String key)throws Exception{
    for(int attempt=0;attempt<90;attempt++){
      var statusRequest=HttpRequest.newBuilder(URI.create(statusUrl)).timeout(java.time.Duration.ofSeconds(20)).header("Authorization","Key "+key).GET().build();
      var statusResponse=http.send(statusRequest,HttpResponse.BodyHandlers.ofString());
      if(statusResponse.statusCode()/100!=2)throw new IllegalStateException("fal.ai status returned HTTP "+statusResponse.statusCode());
      var status=json.readTree(statusResponse.body()).path("status").asText();
      if("COMPLETED".equals(status)){
        var resultRequest=HttpRequest.newBuilder(URI.create(resultUrl)).timeout(java.time.Duration.ofSeconds(30)).header("Authorization","Key "+key).GET().build();
        var resultResponse=http.send(resultRequest,HttpResponse.BodyHandlers.ofString());
        if(resultResponse.statusCode()/100!=2)throw new IllegalStateException("fal.ai result returned HTTP "+resultResponse.statusCode());
        return json.readTree(resultResponse.body());
      }
      if("FAILED".equals(status)||"CANCELLED".equals(status))throw new IllegalStateException("fal.ai generation "+status.toLowerCase());
      Thread.sleep(2000);
    }
    throw new IllegalStateException("fal.ai generation timed out after 3 minutes");
  }

  private byte[] download(String url)throws Exception{
    var response=http.send(HttpRequest.newBuilder(URI.create(url)).timeout(java.time.Duration.ofMinutes(2)).GET().build(),HttpResponse.BodyHandlers.ofByteArray());
    if(response.statusCode()/100!=2)throw new IllegalStateException("Generated image download failed");
    return response.body();
  }

  private static byte[] decodeDataUri(String value){var comma=value.indexOf(',');if(comma<0)throw new IllegalArgumentException("Invalid generated image data");return Base64.getDecoder().decode(value.substring(comma+1));}
  private static String expandPrompt(String prompt){
    var expanded=prompt.trim();
    if(expanded.contains("/photoshoot"))expanded+="\nCreate a premium commercial product photoshoot with studio lighting, clean composition, realistic materials and a polished catalogue-ready finish.";
    if(expanded.contains("/festival"))expanded+="\nUse an authentic Indian festive setting with warm lamps, flowers, rich colours and celebratory atmosphere while keeping the subject clear.";
    expanded+="\nREFERENCE-FIDELITY EDIT: use the uploaded reference image(s) as the single source of truth. Keep the original product package, brand mark, logo, colours, typography, spelling, proportions, food/product appearance and all existing package artwork unchanged. Do not redraw, duplicate, mirror, replace, translate or invent any brand logo, package text or label. Do not add a second product or a second logo. Make only the requested advertising/layout change around the original product. If the request asks for a discount or offer, add one clean, high-contrast badge outside the package with exactly the requested wording in clear Indian English Latin characters; do not alter the package itself. Produce a crisp, highly detailed HD commercial advertisement with a clean composition and realistic lighting. If any new text is required, use English only; never use Devanagari, Arabic, Chinese, Korean or other scripts, and never use fake unreadable lettering.";
    return expanded;
  }

  Post get(UUID id){return jdbc.sql("select social_post_id,prompt,caption,status,error_message,facebook_post_id,image_bytes is not null from industrendindia.social_media_posts where social_post_id=:id").param("id",id).query((r,n)->new Post(r.getObject(1,UUID.class),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getBoolean(7))).optional().orElseThrow(()->new IllegalArgumentException("Social post was not found"));}
  byte[] image(UUID id){return jdbc.sql("select image_bytes from industrendindia.social_media_posts where social_post_id=:id and image_bytes is not null").param("id",id).query(byte[].class).optional().orElseThrow(()->new IllegalArgumentException("Generated image is not ready"));}
  String imageContentType(UUID id){return jdbc.sql("select image_content_type from industrendindia.social_media_posts where social_post_id=:id and image_bytes is not null").param("id",id).query(String.class).optional().orElseThrow(()->new IllegalArgumentException("Image is not ready"));}
  Post review(UUID id){jdbc.sql("update industrendindia.social_media_posts set status='REVIEWED',reviewed_at=clock_timestamp(),updated_at=clock_timestamp() where social_post_id=:id and status in('GENERATED','REVIEWED')").param("id",id).update();return get(id);}

  Post publish(UUID id,String caption){
    var post=get(id); if(!"REVIEWED".equals(post.status()))throw new IllegalArgumentException("Review the image before publishing");
    var finalCaption=caption==null?post.caption():caption.trim();
    jdbc.sql("update industrendindia.social_media_posts set status='PUBLISHING',caption=:c,updated_at=clock_timestamp() where social_post_id=:id").param("c",finalCaption).param("id",id).update();
    try{
      var page=config.required("social.meta.page_id"); var token=config.required("social.meta.page_access_token"); var version=config.get("social.meta.graph_version","v24.0");
      var boundary="----IndusTrend"+UUID.randomUUID().toString().replace("-",""); var out=new ByteArrayOutputStream();
      write(out,"--"+boundary+"\r\nContent-Disposition: form-data; name=\"caption\"\r\n\r\n"+finalCaption+"\r\n");
      var imageType=imageContentType(id); var extension="image/jpeg".equals(imageType)?"jpg":"image/webp".equals(imageType)?"webp":"png";
      write(out,"--"+boundary+"\r\nContent-Disposition: form-data; name=\"source\"; filename=\"industrend."+extension+"\"\r\nContent-Type: "+imageType+"\r\n\r\n"); out.write(image(id)); write(out,"\r\n--"+boundary+"--\r\n");
      var uri=URI.create("https://graph.facebook.com/"+version+"/"+page+"/photos?published=true");
      var request=HttpRequest.newBuilder(uri).timeout(java.time.Duration.ofMinutes(2)).header("Authorization","Bearer "+token).header("Content-Type","multipart/form-data; boundary="+boundary).POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray())).build();
      var response=http.send(request,HttpResponse.BodyHandlers.ofString()); if(response.statusCode()/100!=2)throw new IllegalStateException("Facebook returned HTTP "+response.statusCode()+": "+providerError(response.body()));
      var root=json.readTree(response.body()); var facebookId=root.hasNonNull("post_id")?root.get("post_id").asText():root.path("id").asText();
      jdbc.sql("update industrendindia.social_media_posts set status='PUBLISHED',facebook_post_id=:f,published_at=clock_timestamp(),updated_at=clock_timestamp() where social_post_id=:id").param("f",facebookId).param("id",id).update(); return get(id);
    }catch(Exception e){jdbc.sql("update industrendindia.social_media_posts set status='REVIEWED',error_message=:e,updated_at=clock_timestamp() where social_post_id=:id").param("e",safe(e.getMessage())).param("id",id).update();throw new IllegalStateException("Facebook publishing failed: "+safe(e.getMessage()));}
  }
  private String providerError(String body){try{JsonNode root=json.readTree(body);var message=root.path("error").path("message").asText();return message.isBlank()?"External provider rejected the request":safe(message);}catch(Exception e){return"External provider rejected the request";}}
  private static void write(OutputStream out,String value)throws IOException{out.write(value.getBytes(StandardCharsets.UTF_8));}
  private static String safe(String value){if(value==null)return"External service request failed";return value.length()>480?value.substring(0,480):value;}
}
