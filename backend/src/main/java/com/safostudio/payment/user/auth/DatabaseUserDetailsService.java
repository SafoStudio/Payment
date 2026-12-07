package com.safostudio.payment.user.auth;

import com.safostudio.payment.shared.security.AppUserDetails;
import com.safostudio.payment.user.repository.PlatformRoleRepository;
import com.safostudio.payment.user.repository.UserRepository;
import java.time.Instant;
import java.util.Locale;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.NullMarked;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@NullMarked
public class DatabaseUserDetailsService implements UserDetailsService {
  private final UserRepository users;
  private final PlatformRoleRepository roles;

  @Override
  @Transactional(readOnly = true)
  public AppUserDetails loadUserByUsername(String email) {
    var user =
        users
            .findByEmail(email.strip().toLowerCase(Locale.ROOT))
            .orElseThrow(() -> new UsernameNotFoundException("Identity unavailable"));
    var authorities =
        roles.findByUserId(user.getId()).stream()
            .flatMap(
                role ->
                    Stream.concat(Stream.of("ROLE_" + role.name()), role.permissions().stream()))
            .distinct()
            .map(SimpleGrantedAuthority::new)
            .toList();
    return new AppUserDetails(
        user.getId(),
        user.getEmail(),
        user.getPasswordHash() == null ? "" : user.getPasswordHash(),
        user.isActive(),
        authorities,
        user.getAuthVersion(),
        Instant.now());
  }
}
