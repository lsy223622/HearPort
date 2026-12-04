#pragma once

#include <optional>
#include <span>

#include "hearport/security/remembered_auth.h"

namespace hearport::windows {

class ProtectedCredentialStore {
 public:
  ProtectedCredentialStore() = default;

  ProtectedCredentialStore(const ProtectedCredentialStore&) = delete;
  ProtectedCredentialStore& operator=(const ProtectedCredentialStore&) = delete;
  ProtectedCredentialStore(ProtectedCredentialStore&&) noexcept = default;
  ProtectedCredentialStore& operator=(ProtectedCredentialStore&&) noexcept = default;

  bool Save(const security::RememberedCredential& credential) const noexcept;
  std::optional<security::RememberedCredential> Load(
      std::span<const std::byte> peer) const noexcept;
  bool HasAny() const noexcept;
  bool Remove(std::span<const std::byte> peer) const noexcept;
  bool Remove() const noexcept;
};

}  // namespace hearport::windows
