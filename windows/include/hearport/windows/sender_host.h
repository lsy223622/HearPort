#pragma once
#include <array>
#include <vector>
#include "hearport/windows/sender_authentication.h"
#include "hearport/windows/connection_selection.h"
#include "hearport/windows/usb_tunnel.h"
#include "hearport/windows/service_discovery.h"
namespace hearport::windows {
struct DeviceVolumeState {
  std::uint64_t session;
  unsigned network_number;  // 0 for USB
  ReceiverVolumeState volume;
  bool preferred;
  std::optional<LinkTiming> timing;
};

class SenderHost {
 public:
  using ConnectionHandler=std::function<void(bool,bool,PhysicalPath)>;
  SenderHost(QuicServerOptions options,std::filesystem::path report_root);
  ~SenderHost();
  void Configure(const std::function<void(SenderService&)>& configure);
  void ConfigurePcmLimits(PcmResolution limits);
  bool Start();
  void Stop(std::uint32_t reason = 1);
  bool OpenPairingWindow();
  bool RemovePairing();
  void SetAllowMultiple(bool enabled);
  unsigned connected_count() const;
  std::string pairing_pin() const;
  SenderService& service();
  std::vector<DeviceVolumeState> SystemVolumes(bool sample_timing);
  bool RequestSystemVolume(std::uint64_t session, std::optional<std::uint32_t> percent);
  bool WaitForDebugCompletion(std::chrono::milliseconds timeout);
  void SetConnectionHandler(ConnectionHandler handler) { std::lock_guard lock(mutex_); handler_=std::move(handler); }
  void SetCalibrationRequestHandler(std::function<void(CalibrationOptions)> handler);
  std::string usb_status() const;
 private:
  bool Activate(unsigned index);
  void Connected(unsigned index,bool connected,bool reliable,std::uint64_t session);
  void ReportConnection();
  static constexpr unsigned kReceiverSlots = 5;
  static constexpr unsigned kUsbSlot = 1;
  std::unique_ptr<SenderService> services_[kReceiverSlots];
  std::unique_ptr<SenderAuthentication> authentications_[kReceiverSlots];
  std::array<bool, kReceiverSlots> ready_{};
  std::array<bool, kReceiverSlots> reliable_{};
  std::array<std::uint64_t, kReceiverSlots> volume_sessions_{};
  std::shared_ptr<SenderPairingState> pairing_;
  QuicServerOptions options_;
  mutable std::mutex mutex_;
  std::mutex activation_mutex_;
  std::condition_variable selected_condition_;
  bool has_selected_ = false;
  bool diagnostic_ = false;
  ConnectionSelection selection_;
  unsigned last_=0;
  bool started_=false;
  std::atomic<bool> stopping_{true};
  ConnectionHandler handler_;
  std::string usb_status_="Waiting for USB device";
  UsbTunnel tunnel_;
  ServiceDiscovery discovery_;
};
}
