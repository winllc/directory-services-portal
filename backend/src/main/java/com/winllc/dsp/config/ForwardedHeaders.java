package com.winllc.dsp.config;

import jakarta.servlet.DispatcherType;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.server.autoconfigure.servlet.ForwardedHeaderFilterCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.filter.ForwardedHeaderFilter;

/**
 * With {@code SERVER_FORWARD_HEADERS_STRATEGY=framework}, registers {@link TrustedForwardedHeaderFilter}
 * in the place of Spring Boot's own {@code ForwardedHeaderFilter}, which honours the headers of
 * every peer (P2-INF-01). Boot's registration steps back when a registration of that filter type
 * exists; this one has the same order and dispatcher types, and takes the same customizers (the
 * servlet container's: Tomcat's relative redirects, which single sign-on's way back relies on).
 */
@Configuration(proxyBeanMethods = false)
class ForwardedHeaders {

  @Bean
  @ConditionalOnProperty(name = "server.forward-headers-strategy", havingValue = "framework")
  FilterRegistrationBean<ForwardedHeaderFilter> trustedForwardedHeaderFilter(PortalProperties props,
      ObjectProvider<ForwardedHeaderFilterCustomizer> customizers) {
    List<String> proxies = props.trustedProxyList();
    TrustedForwardedHeaderFilter filter;
    try {
      filter = new TrustedForwardedHeaderFilter(() -> props.getX509().resolvedProxySecret(), proxies);
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException("Refusing to start: API_TRUSTED_PROXIES must list addresses or CIDR ranges separated by \";\""
          + " (for example 10.0.0.5;10.1.0.0/16): " + e.getMessage(), e);
    }
    customizers.orderedStream().forEach(c -> c.customize(filter));
    FilterRegistrationBean<ForwardedHeaderFilter> registration = new FilterRegistrationBean<>(filter);
    registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR);
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
    return registration;
  }
}
