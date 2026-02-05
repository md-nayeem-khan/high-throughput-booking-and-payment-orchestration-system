package com.booking.orchestration.common.crypto;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Bean;

import lombok.extern.slf4j.Slf4j;

/**
 * The {@link FieldCipher} of a service, from {@code platform.encryption.keys.<id>} (base64 of 32
 * bytes each) and {@code platform.encryption.active-key}. Without keys, values are stored in the
 * clear, and a warning says so.
 */
@Slf4j
@AutoConfiguration
@EnableConfigurationProperties(PlatformCryptoAutoConfiguration.EncryptionProperties.class)
public class PlatformCryptoAutoConfiguration {

  @ConfigurationProperties("platform.encryption")
  public record EncryptionProperties(@DefaultValue Map<String, String> keys, String activeKey) {
    public EncryptionProperties {
      keys = Map.copyOf(keys);
    }
  }

  @Bean
  @ConditionalOnMissingBean
  FieldCipher fieldCipher(EncryptionProperties properties) {
    if (properties.keys().isEmpty()) {
      log.warn(
          "No field encryption keys (platform.encryption.keys): personal data is stored in the"
              + " clear. Acceptable in development only.");
      return FieldCipher.disabled();
    }
    var keys = new LinkedHashMap<String, byte[]>();
    properties.keys().forEach((id, key) -> keys.put(id, Base64.getDecoder().decode(key.trim())));
    var active = properties.activeKey();
    if (active == null || active.isBlank()) {
      if (keys.size() != 1) {
        throw new IllegalStateException(
            "Several encryption keys: name the one to use in platform.encryption.active-key");
      }
      active = keys.keySet().iterator().next();
    }
    return new FieldCipher(keys, active);
  }
}
