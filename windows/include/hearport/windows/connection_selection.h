#pragma once
#include <algorithm>
#include <cstdint>
#include <optional>
#include <string>
#include <vector>
namespace hearport::windows {
enum class PhysicalPath { network, usb };
class ConnectionSelection {
 public:
  void SetPinned(bool pinned) { pinned_ = pinned; }
  void SetKeepPath(bool pinned) { keep_path_ = pinned; }
  std::vector<std::uint64_t> SetAllowMultiple(bool enabled) {
    allow_multiple_ = enabled;
    std::vector<std::uint64_t> displaced;
    if (!enabled && links_.size() > 1) {
      const auto keep = active();
      std::erase_if(links_, [&](const Link& link) {
        if (link.id == keep) return false;
        displaced.push_back(link.id);
        return true;
      });
    }
    return displaced;
  }

  bool Activate(std::uint64_t id, PhysicalPath path, const std::string& peer,
                std::vector<std::uint64_t>* displaced = nullptr) {
    if (Contains(id)) return true;
    if ((keep_path_ && used_) || (pinned_ && (!links_.empty() || path == PhysicalPath::usb))) return false;
    const auto conflict = std::ranges::find_if(links_, [&](const Link& link) {
      return !allow_multiple_ || (!peer.empty() && link.peer == peer);
    });
    if (conflict != links_.end()) {
      if (path != PhysicalPath::usb || conflict->path == PhysicalPath::usb) return false;
      if (displaced) displaced->push_back(conflict->id);
      links_.erase(conflict);
    }
    used_ = true;
    links_.push_back({id, path, peer});
    return true;
  }
  void Closed(std::uint64_t id) {
    std::erase_if(links_, [id](const Link& link) { return link.id == id; });
  }
  bool Contains(std::uint64_t id) const {
    return std::ranges::any_of(links_, [id](const Link& link) { return link.id == id; });
  }
  std::size_t size() const { return links_.size(); }
  std::optional<std::uint64_t> active() const {
    const auto usb = std::ranges::find_if(links_, [](const Link& link) {
      return link.path == PhysicalPath::usb;
    });
    if (usb != links_.end()) return usb->id;
    return links_.empty() ? std::nullopt : std::optional(links_.front().id);
  }
 private:
  struct Link { std::uint64_t id; PhysicalPath path; std::string peer; };
  std::vector<Link> links_;
  bool allow_multiple_ = false;
  bool pinned_ = false;
  bool keep_path_ = false, used_ = false;
};
}
