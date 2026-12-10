#include "hearport/windows/sender_host.h"
#include <iomanip>
#include <sstream>
namespace hearport::windows {
SenderHost::SenderHost(QuicServerOptions options,std::filesystem::path root)
    :pairing_(std::make_shared<SenderPairingState>()),options_(options) {
  for(unsigned i=0;i<kReceiverSlots;++i) {
    auto endpoint=options;
    endpoint.loopback_only=i==kUsbSlot;
    endpoint.listen=i<=kUsbSlot;
    if(i) endpoint.port=0;
    endpoint.diagnostic_log=[this,i](std::string_view line) {
      if(options_.diagnostic_log) options_.diagnostic_log(std::string(i==kUsbSlot?"path=usb ":"path=network ")+std::string(line));
    };
    services_[i]=std::make_unique<SenderService>(endpoint);
    authentications_[i]=std::make_unique<SenderAuthentication>(*services_[i],options.certificate_spki_sha256,ProtectedCredentialStore{},root,pairing_);
    services_[i]->SetControlHandler([this,i](auto bytes) { return authentications_[i]->HandleControlPayload(bytes); });
    services_[i]->SetClosedHandler([this,i] {
      authentications_[i]->Reset();
      if(i==kUsbSlot) tunnel_.OnQuicClosed();
    });
    services_[i]->SetResetHandler([this,i] { authentications_[i]->OnCaptureReset(); });
    services_[i]->SetDebugEndedHandler([this,i](auto id,auto reason) { authentications_[i]->OnDebugSessionEnded(id,reason); });
    services_[i]->SetActivationHandler([this,i] { return Activate(i); });
    if(i==kUsbSlot) {
      services_[i]->SetBudgetHandler([this](std::uint32_t ms) { tunnel_.SetMaximumLatency(std::chrono::milliseconds(ms)); });
      authentications_[i]->SetPeerEndingHandler([this] { tunnel_.OnPeerEnding(); });
    }
    if(i>kUsbSlot) services_[0]->quic_server().AddReceiverSlot(services_[i]->quic_server());
    authentications_[i]->SetConnectionHandler([this,i](bool connected,bool reliable,std::uint64_t session) {
      Connected(i,connected,reliable,session);
    });
  }
}
SenderHost::~SenderHost() { Stop(); }
void SenderHost::SetCalibrationRequestHandler(std::function<void(CalibrationOptions)> handler) {
  for(auto& authentication:authentications_) authentication->SetCalibrationRequestHandler(handler);
}
void SenderHost::ConfigurePcmLimits(PcmResolution limits) {
  for(auto& service:services_) service->ConfigurePcmLimits(limits);
}
void SenderHost::Configure(const std::function<void(SenderService&)>& configure) {
  for(auto& service:services_) configure(*service);
  selection_.SetPinned(services_[0]->network_probe());
  selection_.SetKeepPath(services_[0]->debug_duration().has_value());
  diagnostic_=services_[0]->network_probe() || services_[0]->debug_duration().has_value() || services_[0]->music_test();
}
bool SenderHost::Start() {
  if(started_) return false;
  { std::lock_guard lock(mutex_); stopping_=false; }
  if(!diagnostic_) {
    for(unsigned i=kUsbSlot+1;i<kReceiverSlots;++i) {
      if(!services_[i]->Start()) {
        for(unsigned started=kUsbSlot+1;started<i;++started) services_[started]->Stop();
        stopping_=true;
        return false;
      }
    }
  }
  if(!services_[0]->Start()) {
    for(unsigned i=kUsbSlot+1;i<kReceiverSlots;++i) services_[i]->Stop();
    stopping_=true;
    return false;
  }
  started_=true;
  if(services_[0]->network_probe()) {
    std::lock_guard lock(mutex_); usb_status_="Network test uses network connection";
  } else if(services_[1]->Start()) {
    tunnel_.Start(services_[1]->local_port(),options_.certificate_spki_sha256,[this](std::string status) {
      const bool available=status=="USB available";
      { std::lock_guard lock(mutex_); usb_status_=std::move(status); }
      if(!available) services_[1]->CloseConnection();
    },options_.diagnostic_log);
  } else { std::lock_guard lock(mutex_); usb_status_="USB listener unavailable"; }
  std::wostringstream identity; identity<<std::hex<<std::setfill(L'0');
  for(auto byte:options_.certificate_spki_sha256) identity<<std::setw(2)<<std::to_integer<unsigned>(byte);
  if(!discovery_.Start(services_[0]->local_port(),identity.str()) && options_.diagnostic_log) options_.diagnostic_log("network_discovery_unavailable");
  return true;
}
bool SenderHost::Activate(unsigned index) {
  std::lock_guard transition(activation_mutex_);
  if(stopping_) return false;
  std::vector<std::uint64_t> displaced;
  {
    std::lock_guard lock(mutex_);
    if(!selection_.Activate(index+1,index==kUsbSlot?PhysicalPath::usb:PhysicalPath::network,
                            services_[index]->authenticated_peer(), &displaced)) return false;
    for(auto id:displaced) ready_[id-1]=false;
    last_=static_cast<unsigned>(*selection_.active()-1);
    has_selected_=true;
    selected_condition_.notify_all();
  }
  for(auto id:displaced) services_[id-1]->SuspendForHandover();
  return true;
}
void SenderHost::Connected(unsigned index,bool connected,bool reliable,std::uint64_t session) {
  {
    std::lock_guard lock(mutex_);
    if(!selection_.Contains(index+1)) return;
    ready_[index]=connected;
    reliable_[index]=reliable;
    volume_sessions_[index]=connected ? session : 0;
    if(!connected) selection_.Closed(index+1);
    if(auto id=selection_.active()) last_=static_cast<unsigned>(*id-1);
  }
  ReportConnection();
}
void SenderHost::ReportConnection() {
  std::lock_guard lock(mutex_);
  if(!handler_ || stopping_) return;
  const auto id=selection_.active();
  const auto preferred=id && ready_[*id-1] ? *id-1 : kReceiverSlots;
  if(preferred!=kReceiverSlots) {
    handler_(true,reliable_[preferred],preferred==kUsbSlot?PhysicalPath::usb:PhysicalPath::network);
    return;
  }
  const auto next=std::ranges::find(ready_,true);
  if(next==ready_.end()) handler_(false,false,PhysicalPath::network);
  else handler_(true,reliable_[next-ready_.begin()],next-ready_.begin()==kUsbSlot?PhysicalPath::usb:PhysicalPath::network);
}
unsigned SenderHost::connected_count() const {
  std::lock_guard lock(mutex_);
  return static_cast<unsigned>(std::ranges::count(ready_,true));
}
void SenderHost::SetAllowMultiple(bool enabled) {
  std::lock_guard transition(activation_mutex_);
  std::vector<std::uint64_t> displaced;
  {
    std::lock_guard lock(mutex_);
    displaced=selection_.SetAllowMultiple(enabled && !diagnostic_);
    for(auto id:displaced) ready_[id-1]=false;
  }
  for(auto id:displaced) services_[id-1]->SuspendForHandover();
  if(!displaced.empty()) ReportConnection();
}
void SenderHost::Stop(std::uint32_t reason) {
  if(!started_) return;
  { std::lock_guard lock(mutex_); stopping_=true; }
  selected_condition_.notify_all();
  services_[0]->quic_server().StopListening();
  services_[kUsbSlot]->quic_server().StopListening();
  for(auto& service:services_) service->NotifyUserStop(reason);
  tunnel_.Stop(); discovery_.Stop();
  { std::lock_guard transition(activation_mutex_); }
  for(unsigned i=kReceiverSlots;i>0;--i) services_[i-1]->Stop();
  started_=false;
}
bool SenderHost::OpenPairingWindow() { return authentications_[0]->OpenPairingWindow(); }
bool SenderHost::RemovePairing() {
  std::lock_guard lock(pairing_->mutex);
  if (!ProtectedCredentialStore{}.Remove()) return false;
  ++pairing_->epoch;
  pairing_->window.Close(); pairing_->ready = false;
  return true;
}
std::string SenderHost::pairing_pin() const { return authentications_[0]->pairing_pin(); }
SenderService& SenderHost::service() { std::lock_guard lock(mutex_); return *services_[last_]; }
std::vector<DeviceVolumeState> SenderHost::SystemVolumes(bool sample_timing) {
  std::array<std::uint64_t, kReceiverSlots> sessions{};
  unsigned preferred;
  {
    std::lock_guard lock(mutex_);
    if (stopping_) return {};
    preferred = last_;
    for (unsigned i = 0; i < kReceiverSlots; ++i)
      if (ready_[i]) sessions[i] = volume_sessions_[i];
  }
  std::vector<DeviceVolumeState> result;
  for (unsigned i = 0; i < kReceiverSlots; ++i) {
    if (!sessions[i]) continue;
    if (const auto volume = authentications_[i]->ReceiverVolume(sessions[i])) {
      result.push_back({sessions[i], i == kUsbSlot ? 0 : i + (i < kUsbSlot ? 1 : 0), *volume,
                        i == preferred, sample_timing ? services_[i]->ReadLinkTiming() : std::nullopt});
    }
  }
  return result;
}
bool SenderHost::RequestSystemVolume(std::uint64_t session, std::optional<std::uint32_t> percent) {
  unsigned index = kReceiverSlots;
  {
    std::lock_guard lock(mutex_);
    if (!session || stopping_) return false;
    const auto found = std::ranges::find(volume_sessions_, session);
    index = static_cast<unsigned>(found - volume_sessions_.begin());
    if (index == kReceiverSlots || !ready_[index]) return false;
  }
  return authentications_[index]->RequestSystemVolume(session, percent);
}
bool SenderHost::WaitForDebugCompletion(std::chrono::milliseconds timeout) {
  const auto until=std::chrono::steady_clock::now()+timeout;
  std::unique_lock lock(mutex_);
  if(!selected_condition_.wait_until(lock,until,[this] { return has_selected_ || stopping_; }) || stopping_) return false;
  auto* selected=services_[last_].get();
  lock.unlock();
  return selected->WaitForDebugCompletion(std::chrono::duration_cast<std::chrono::milliseconds>(until-std::chrono::steady_clock::now()));
}
std::string SenderHost::usb_status() const { std::lock_guard lock(mutex_); return usb_status_; }
}
