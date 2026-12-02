package com.safostudio.payment.shared.jdbc;

import java.util.List;
import org.jspecify.annotations.NullMarked;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jdbc.repository.config.AbstractJdbcConfiguration;

@Configuration
public class JdbcConfig extends AbstractJdbcConfiguration {

  @NullMarked
  @Override
  protected List<?> userConverters() {
    return List.of(new EnumToStringConverter());
  }
}
