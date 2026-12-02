package com.safostudio.payment.user.auth.service;

import com.safostudio.payment.organization.service.InvitationDelivery;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@RequiredArgsConstructor
public class IdentityMailService implements InvitationDelivery {
  private final ObjectProvider<JavaMailSender> senders;
  private final Environment environment;

  @Value("${payment.identity.delivery:smtp}")
  private String delivery;

  @Value("${payment.identity.public-base-url:http://localhost:4200}")
  private String baseUrl;

  @Value("${payment.identity.mail-from:no-reply@localhost}")
  private String from;

  public void requireConfigured() {
    if ("local".equals(delivery) && environment.acceptsProfiles(Profiles.of("local", "test")))
      return;
    if (!"smtp".equals(delivery) || senders.getIfAvailable() == null) throw unavailable();
  }

  public void send(IdentityTokenService.Dispatch dispatch) {
    String route =
        dispatch.purpose() == IdentityTokenService.Purpose.VERIFY_EMAIL
            ? "/verify-email"
            : "/reset-password";
    send(
        dispatch.email(),
        dispatch.purpose() == IdentityTokenService.Purpose.VERIFY_EMAIL
            ? "Verify your email"
            : "Reset your password",
        route,
        dispatch.token());
  }

  @Override
  public void deliver(String email, String organizationName, String token) {
    send(email, "Organization invitation", "/accept-invitation", token);
  }

  private void send(String email, String subject, String route, String token) {
    requireConfigured();
    String body =
        subject
            + "\n\n"
            + baseUrl.replaceAll("/+$", "")
            + route
            + "?token="
            + token
            + "\n\nIf you did not request this, ignore this message.";
    try {
      if ("local".equals(delivery)) {
        Path directory = Path.of("target", "local-mail");
        Files.createDirectories(directory);
        Files.writeString(
            directory.resolve(UUID.randomUUID() + ".eml"),
            "To: " + email + "\nSubject: " + subject + "\n\n" + body);
      } else {
        var message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(email);
        message.setSubject(subject);
        message.setText(body);
        senders.getObject().send(message);
      }
    } catch (IOException | org.springframework.mail.MailException failure) {
      throw unavailable();
    }
  }

  private ResponseStatusException unavailable() {
    return new ResponseStatusException(
        HttpStatus.SERVICE_UNAVAILABLE, "Email delivery unavailable; try again later");
  }
}
