package com.patientcard.patient_card_backend.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.ArrayList;
import java.util.List;

/**
 * 静态资源：禁止缓存，避免宿主 iframe 仍跑旧版 patient-card.js。
 * CORS：默认仅允许本机 localhost/127.0.0.1 任意端口；宿主跨源部署时通过
 * 环境变量 PATIENT_CARD_ALLOWED_ORIGINS（逗号分隔的完整 Origin，
 * 如 https://host.example）显式放行，不再使用通配 *。
 */
@Configuration
public class WebCorsConfig implements WebMvcConfigurer {

  @Value("${patient-card.cors.allowed-origins:${PATIENT_CARD_ALLOWED_ORIGINS:}}")
  private String allowedOrigins;

  static String[] resolveAllowedOrigins(String configured) {
    List<String> origins = new ArrayList<>();
    if (configured != null) {
      for (String part : configured.split(",")) {
        String origin = part.trim();
        if (!origin.isEmpty() && !"*".equals(origin)) {
          origins.add(origin);
        }
      }
    }
    if (origins.isEmpty()) {
      origins.add("http://localhost:*");
      origins.add("http://127.0.0.1:*");
      origins.add("https://localhost:*");
      origins.add("https://127.0.0.1:*");
    }
    return origins.toArray(new String[0]);
  }

  @Override
  public void addCorsMappings(CorsRegistry registry) {
    registry.addMapping("/**")
        .allowedOriginPatterns(resolveAllowedOrigins(allowedOrigins))
        .allowedMethods("GET", "POST", "PUT", "OPTIONS")
        .allowedHeaders("Content-Type", "X-Theme-Key", "X-Group-Edit-Key", "X-Edit-Key")
        .exposedHeaders("X-Server-Time")
        .allowCredentials(false)
        .maxAge(3600);
  }

  @Override
  public void addResourceHandlers(ResourceHandlerRegistry registry) {
    registry.addResourceHandler("/**")
        .addResourceLocations("classpath:/static/")
        .setCachePeriod(0);
  }
}
