#include "hearport/windows/credential_store.h"

#include <array>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <string_view>

#if defined(_WIN32)
#include <windows.h>
#include <wincred.h>

#include <dpapi.h>

#pragma comment(lib, "advapi32.lib")
#pragma comment(lib, "crypt32.lib")
#endif

namespace hearport::windows {
namespace {

constexpr wchar_t kCredentialTarget[] = L"HearPort/v1/remembered";
constexpr wchar_t kPeerPrefix[] = L"HearPort/v1/remembered/";
constexpr wchar_t kPeerFilter[] = L"HearPort/v1/remembered/*";
constexpr std::size_t kSerializedBytes =
    security::kPeerIdBytes + security::kPairSecretBytes +
    security::kSha256Bytes;

using SerializedCredential = std::array<std::byte, kSerializedBytes>;

SerializedCredential Serialize(
    const security::RememberedCredential& credential) noexcept {
  SerializedCredential serialized{};
  std::size_t offset = 0;
  std::memcpy(serialized.data() + offset, credential.peer_id.data(),
              credential.peer_id.size());
  offset += credential.peer_id.size();
  std::memcpy(serialized.data() + offset, credential.pair_secret.data(),
              credential.pair_secret.size());
  offset += credential.pair_secret.size();
  std::memcpy(serialized.data() + offset,
              credential.windows_spki_sha256.data(),
              credential.windows_spki_sha256.size());
  return serialized;
}

security::RememberedCredential Deserialize(
    const SerializedCredential& serialized) noexcept {
  security::RememberedCredential credential;
  std::size_t offset = 0;
  std::memcpy(credential.peer_id.data(), serialized.data() + offset,
              credential.peer_id.size());
  offset += credential.peer_id.size();
  std::memcpy(credential.pair_secret.data(), serialized.data() + offset,
              credential.pair_secret.size());
  offset += credential.pair_secret.size();
  std::memcpy(credential.windows_spki_sha256.data(), serialized.data() + offset,
              credential.windows_spki_sha256.size());
  return credential;
}

#if defined(_WIN32)
auto PeerTarget(std::span<const std::byte> peer) noexcept {
  std::array<wchar_t, std::size(kPeerPrefix) + 2 * security::kPeerIdBytes> target{};
  constexpr std::wstring_view prefix(kPeerPrefix);
  prefix.copy(target.data(), prefix.size());
  constexpr wchar_t digits[] = L"0123456789abcdef";
  auto index = prefix.size();
  for (auto value : peer) {
    const auto byte = std::to_integer<unsigned>(value);
    target[index++] = digits[byte >> 4];
    target[index++] = digits[byte & 15];
  }
  return target;
}

bool DeleteTarget(const wchar_t* target) noexcept {
  return CredDeleteW(target, CRED_TYPE_GENERIC, 0) || GetLastError() == ERROR_NOT_FOUND;
}

bool IsPeerTarget(const wchar_t* target) noexcept {
  const std::wstring_view name(target);
  const std::wstring_view prefix(kPeerPrefix);
  return name.starts_with(prefix) && name.size() == prefix.size() + 2 * security::kPeerIdBytes &&
      name.substr(prefix.size()).find_first_not_of(L"0123456789abcdef") == std::wstring_view::npos;
}
#endif
}  // namespace

bool ProtectedCredentialStore::Save(
    const security::RememberedCredential& credential) const noexcept {
#if defined(_WIN32)
  auto serialized = Serialize(credential);
  DATA_BLOB input{};
  input.cbData = static_cast<DWORD>(serialized.size());
  input.pbData = reinterpret_cast<BYTE*>(
      const_cast<std::byte*>(serialized.data()));
  DATA_BLOB protected_blob{};
  if (!CryptProtectData(&input, L"HearPort v1 remembered credential", nullptr,
                        nullptr, nullptr, CRYPTPROTECT_UI_FORBIDDEN,
                        &protected_blob)) {
    SecureZeroMemory(serialized.data(), serialized.size());
    return false;
  }

  CREDENTIALW stored{};
  stored.Type = CRED_TYPE_GENERIC;
  auto target = PeerTarget(credential.peer_id);
  stored.TargetName = target.data();
  stored.CredentialBlobSize = protected_blob.cbData;
  stored.CredentialBlob = protected_blob.pbData;
  stored.Persist = CRED_PERSIST_LOCAL_MACHINE;
  const bool success = CredWriteW(&stored, 0) == TRUE;
  SecureZeroMemory(serialized.data(), serialized.size());
  SecureZeroMemory(protected_blob.pbData, protected_blob.cbData);
  LocalFree(protected_blob.pbData);
  return success;
#else
  (void)credential;
  return false;
#endif
}

namespace {
#if defined(_WIN32)
std::optional<security::RememberedCredential> ReadTarget(const wchar_t* target) noexcept {
  PCREDENTIALW stored = nullptr;
  if (!CredReadW(target, CRED_TYPE_GENERIC, 0, &stored)) {
    return std::nullopt;
  }
  std::optional<security::RememberedCredential> result;
  if (stored->CredentialBlob != nullptr &&
      stored->CredentialBlobSize > 0) {
    DATA_BLOB protected_blob{};
    protected_blob.cbData = stored->CredentialBlobSize;
    protected_blob.pbData = stored->CredentialBlob;
    DATA_BLOB unprotected_blob{};
    SerializedCredential serialized{};
    if (CryptUnprotectData(&protected_blob, nullptr, nullptr, nullptr, nullptr,
                           CRYPTPROTECT_UI_FORBIDDEN, &unprotected_blob) &&
        unprotected_blob.cbData == kSerializedBytes) {
      std::memcpy(serialized.data(), unprotected_blob.pbData,
                  serialized.size());
      result = Deserialize(serialized);
      SecureZeroMemory(serialized.data(), serialized.size());
    }
    SecureZeroMemory(serialized.data(), serialized.size());
    if (unprotected_blob.pbData != nullptr) {
      SecureZeroMemory(unprotected_blob.pbData, unprotected_blob.cbData);
      LocalFree(unprotected_blob.pbData);
    }
  }
  CredFree(stored);
  return result;
}
#endif
}  // namespace

std::optional<security::RememberedCredential> ProtectedCredentialStore::Load(
    std::span<const std::byte> peer) const noexcept {
#if defined(_WIN32)
  if (peer.size() != security::kPeerIdBytes) return std::nullopt;
  auto result = ReadTarget(PeerTarget(peer).data());
  if (!result) result = ReadTarget(kCredentialTarget);
  if (result && security::ConstantTimeEqual(peer, result->peer_id)) return result;
#else
  (void)peer;
#endif
  return std::nullopt;
}

bool ProtectedCredentialStore::HasAny() const noexcept {
#if defined(_WIN32)
  if (ReadTarget(kCredentialTarget)) return true;
  DWORD count = 0;
  PCREDENTIALW* records = nullptr;
  if (!CredEnumerateW(kPeerFilter, 0, &count, &records)) return false;
  bool found = false;
  for (DWORD i = 0; i < count && !found; ++i)
    found = records[i]->Type == CRED_TYPE_GENERIC && IsPeerTarget(records[i]->TargetName);
  CredFree(records);
  return found;
#else
  return false;
#endif
}

bool ProtectedCredentialStore::Remove(std::span<const std::byte> peer) const noexcept {
#if defined(_WIN32)
  if (peer.size() != security::kPeerIdBytes || !DeleteTarget(PeerTarget(peer).data())) return false;
  auto legacy = ReadTarget(kCredentialTarget);
  return !legacy || !security::ConstantTimeEqual(peer, legacy->peer_id) || DeleteTarget(kCredentialTarget);
#else
  (void)peer;
  return false;
#endif
}

bool ProtectedCredentialStore::Remove() const noexcept {
#if defined(_WIN32)
  bool removed = DeleteTarget(kCredentialTarget);
  DWORD count = 0;
  PCREDENTIALW* records = nullptr;
  if (!CredEnumerateW(kPeerFilter, 0, &count, &records))
    return GetLastError() == ERROR_NOT_FOUND && removed;
  for (DWORD i = 0; i < count; ++i) {
    if (records[i]->Type == CRED_TYPE_GENERIC && IsPeerTarget(records[i]->TargetName))
      removed = DeleteTarget(records[i]->TargetName) && removed;
  }
  CredFree(records);
  return removed;
#else
  return false;
#endif
}

}  // namespace hearport::windows
