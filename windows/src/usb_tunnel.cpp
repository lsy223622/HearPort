#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <objbase.h>
#include <xmllite.h>
#include <shlwapi.h>
#include <wrl/client.h>
#include "hearport/windows/usb_tunnel.h"
#include "android_accessory.h"
#include <algorithm>
#include <array>
#include <atomic>
#include <cstring>
#include <map>
#include <optional>
#include <stdexcept>
#include <system_error>
#include <thread>
#include <utility>

namespace hearport::windows {
std::vector<std::byte> EncodeUsbPacket(std::span<const std::byte> payload) {
  if(payload.empty() || payload.size()>65535) throw std::invalid_argument("USB packet length");
  std::vector<std::byte> result{std::byte{'H'},std::byte{'P'},std::byte{'U'},std::byte{'Q'},
    std::byte{1},std::byte{0},std::byte(payload.size()>>8),std::byte(payload.size()&255)};
  result.insert(result.end(),payload.begin(),payload.end()); return result;
}
std::vector<std::byte> EncodeUsbPeerIdentity(std::span<const std::byte> spki_sha256) {
  if(spki_sha256.size()!=32) throw std::invalid_argument("USB peer identity length");
  constexpr char hex[]="0123456789abcdef";
  std::vector<std::byte> payload;
  payload.reserve(64);
  for(auto byte:spki_sha256) {
    const auto value=std::to_integer<unsigned>(byte);
    payload.push_back(std::byte(hex[value>>4])); payload.push_back(std::byte(hex[value&15]));
  }
  auto frame=EncodeUsbPacket(payload); frame[5]=std::byte{1}; return frame;
}
bool UsbPacketDecoder::Push(std::span<const std::byte> input, std::vector<std::vector<std::byte>>& out) {
  // Consume incrementally so a coalesced read cannot evade the frame memory bound.
  for(auto byte:input) {
    buffer_.push_back(byte);
    if(buffer_.size()<8) continue;
    const auto size=(std::to_integer<unsigned>(buffer_[6])<<8)|std::to_integer<unsigned>(buffer_[7]);
    if(buffer_[0]!=std::byte{'H'} || buffer_[1]!=std::byte{'P'} || buffer_[2]!=std::byte{'U'} ||
       buffer_[3]!=std::byte{'Q'} || buffer_[4]!=std::byte{1} || buffer_[5]!=std::byte{0} || !size) return false;
    if(buffer_.size()==size+8) { out.emplace_back(buffer_.begin()+8,buffer_.end()); buffer_.clear(); }
  }
  return true;
}
bool UsbPacketQueue::Push(std::span<const std::byte> bytes, Clock::time_point at) {
  if(bytes.empty() || bytes.size()>65535 || bytes_+bytes.size()>65536 || frames_.size()>=128) return false;
  frames_.push_back({EncodeUsbPacket(bytes),0,at}); bytes_+=bytes.size(); return true;
}
std::span<const std::byte> UsbPacketQueue::Front() const {
  if(frames_.empty()) return {};
  return std::span(frames_.front().bytes).subspan(frames_.front().offset);
}
void UsbPacketQueue::Consume(std::size_t size) {
  if(frames_.empty() || size>Front().size()) throw std::invalid_argument("USB write completion");
  auto& frame=frames_.front(); frame.offset+=size;
  if(frame.offset==frame.bytes.size()) { bytes_-=frame.bytes.size()-8; frames_.pop_front(); }
}
bool UsbPacketQueue::Expired(Clock::time_point now,std::chrono::milliseconds limit) const {
  return !frames_.empty() && now-frames_.front().at>=limit;
}
namespace {
using Microsoft::WRL::ComPtr;
struct Plist { std::wstring text; std::map<std::wstring,Plist> dict; std::vector<Plist> array; };
std::wstring Name(IXmlReader* reader) { const wchar_t* value=nullptr; reader->GetLocalName(&value,nullptr); return value?value:L""; }
bool Element(IXmlReader* reader,Plist& node,unsigned depth=0) {
  if(depth>16) return false;
  const auto tag=Name(reader); const bool dict=tag==L"dict", array=tag==L"array";
  if(reader->IsEmptyElement()) return true;
  XmlNodeType kind; std::wstring key;
  while(reader->Read(&kind)==S_OK) {
    if(kind==XmlNodeType_EndElement) return true;
    if(kind==XmlNodeType_Text || kind==XmlNodeType_CDATA) {
      const wchar_t* text=nullptr; UINT length=0;
      if(FAILED(reader->GetValue(&text,&length))) return false;
      node.text.append(text,length);
    } else if(kind==XmlNodeType_Element) {
      const auto child_tag=Name(reader); Plist child;
      if(!Element(reader,child,depth+1)) return false;
      if(dict) {
        if(child_tag==L"key") key=child.text;
        else { if(key.empty()) return false; node.dict.emplace(std::move(key),std::move(child)); key.clear(); }
      } else if(array) node.array.push_back(std::move(child));
      else if(tag==L"plist") node=std::move(child);
    }
  }
  return false;
}
Plist Parse(std::string_view xml) {
  if(xml.empty() || xml.size()>1048576) throw std::runtime_error("invalid Apple service plist length");
  std::string safe(xml);
  if(const auto start=safe.find("<!DOCTYPE"); start!=std::string::npos) {
    const auto end=safe.find('>',start);
    if(end==std::string::npos || safe.substr(start,end-start).find('[')!=std::string::npos) throw std::runtime_error("unexpected plist DTD");
    safe.erase(start,end-start+1);
  }
  ComPtr<IStream> stream; stream.Attach(SHCreateMemStream(reinterpret_cast<const BYTE*>(safe.data()),static_cast<UINT>(safe.size())));
  ComPtr<IXmlReader> reader;
  if(!stream || FAILED(CreateXmlReader(__uuidof(IXmlReader),reinterpret_cast<void**>(reader.GetAddressOf()),nullptr)) ||
     FAILED(reader->SetProperty(XmlReaderProperty_DtdProcessing,DtdProcessing_Prohibit)) ||
     FAILED(reader->SetInput(stream.Get()))) throw std::runtime_error("cannot parse Apple service plist");
  XmlNodeType kind;
  while(reader->Read(&kind)==S_OK) if(kind==XmlNodeType_Element) {
    Plist root; if(Name(reader.Get())!=L"plist" || !Element(reader.Get(),root)) break; return root;
  }
  throw std::runtime_error("malformed Apple service plist");
}
std::vector<std::uint32_t> Devices(const Plist& root) {
  std::vector<std::uint32_t> result;
  const auto add=[&](const Plist& item) {
    const auto id=item.dict.find(L"DeviceID"), props=item.dict.find(L"Properties");
    if(id==item.dict.end() || props==item.dict.end()) return;
    const auto type=props->second.dict.find(L"ConnectionType");
    if(type==props->second.dict.end() || type->second.text!=L"USB") return;
    try { auto number=std::stoul(id->second.text); if(number && number<=UINT32_MAX) result.push_back(static_cast<std::uint32_t>(number)); } catch(...) {}
  };
  if(auto items=root.dict.find(L"DeviceList"); items!=root.dict.end()) for(const auto& item:items->second.array) { if(result.size()==8) break; add(item); }
  else add(root);
  return result;
}
bool DeviceChange(std::span<const std::uint32_t> known,const Plist& event) {
  if(auto type=event.dict.find(L"MessageType"); type!=event.dict.end() && type->second.text==L"Detached") return true;
  const auto attached=Devices(event);
  return std::any_of(attached.begin(),attached.end(),[&](auto id) { return std::find(known.begin(),known.end(),id)==known.end(); });
}
bool DeviceDetached(std::uint32_t device,const Plist& event) {
  const auto type=event.dict.find(L"MessageType"), id=event.dict.find(L"DeviceID");
  return type!=event.dict.end() && type->second.text==L"Detached" &&
      id!=event.dict.end() && id->second.text==std::to_wstring(device);
}
struct Socket {
  SOCKET fd=INVALID_SOCKET;
  Socket()=default; explicit Socket(SOCKET value):fd(value) {}
  ~Socket() { if(fd!=INVALID_SOCKET) closesocket(fd); }
  Socket(Socket&& other) noexcept:fd(std::exchange(other.fd,INVALID_SOCKET)) {}
  Socket& operator=(Socket&& other) noexcept { std::swap(fd,other.fd); return *this; }
  Socket(const Socket&)=delete;
};
sockaddr_in Address(std::uint16_t port) { sockaddr_in result{}; result.sin_family=AF_INET; result.sin_addr.s_addr=htonl(INADDR_LOOPBACK); result.sin_port=htons(port); return result; }
void Nonblocking(SOCKET socket) { u_long value=1; if(ioctlsocket(socket,FIONBIO,&value)) throw std::runtime_error("socket nonblocking failed"); }
bool Ready(SOCKET socket,bool write,int milliseconds=100,bool check_except=false) {
  fd_set set; FD_ZERO(&set); FD_SET(socket,&set);
  fd_set except;
  if(check_except) { FD_ZERO(&except); FD_SET(socket,&except); }
  timeval wait{milliseconds/1000,(milliseconds%1000)*1000};
  return select(0,write?nullptr:&set,write?&set:nullptr,check_except?&except:nullptr,&wait)>0;
}
bool TransferTimedOut(const std::system_error& error) {
  const auto code=error.code().value();
  return code==ERROR_SEM_TIMEOUT || code==ERROR_TIMEOUT;
}
}
std::vector<std::uint32_t> ParseUsbDevices(std::string_view xml) { try { return Devices(Parse(xml)); } catch(...) { return {}; } }
bool IsUsbDeviceChange(std::span<const std::uint32_t> known,std::string_view xml) { return DeviceChange(known,Parse(xml)); }
bool IsUsbDeviceDetached(std::uint32_t device,std::string_view xml) { return DeviceDetached(device,Parse(xml)); }
struct UsbTunnel::Impl {
  std::atomic<bool> stop{false}; std::atomic<long long> maximum_ms{100};
  std::atomic<unsigned> quic_closes{0};
  std::atomic<unsigned> peer_ends{0};
  std::thread worker; std::uint16_t port=0; StatusHandler status; LogHandler log;
  std::string last_status;
  std::chrono::steady_clock::time_point last_status_logged{};
  std::vector<std::byte> peer_identity_frame;
  void ReportStatus(std::string message) {
    const auto now=std::chrono::steady_clock::now();
    if(message!=last_status || now-last_status_logged>=std::chrono::seconds(30)) {
      if(log) log("usb_tunnel_status reason="+message);
      last_status=message; last_status_logged=now;
    }
    if(status) status(std::move(message));
  }
  void Check() { if(stop) throw std::runtime_error("stopped"); }
  Socket Connect() {
    Socket socket(::socket(AF_INET,SOCK_STREAM,IPPROTO_TCP)); if(socket.fd==INVALID_SOCKET) throw std::runtime_error("USB socket unavailable");
    Nonblocking(socket.fd); auto address=Address(27015);
    if(connect(socket.fd,reinterpret_cast<sockaddr*>(&address),sizeof(address))==SOCKET_ERROR && WSAGetLastError()!=WSAEWOULDBLOCK) throw std::runtime_error("Apple device service unavailable");
    auto end=std::chrono::steady_clock::now()+std::chrono::seconds(2);
    while(!Ready(socket.fd,true,100,true)) { Check(); if(std::chrono::steady_clock::now()>=end) throw std::runtime_error("Apple device service unavailable"); }
    int error=0,len=sizeof(error); getsockopt(socket.fd,SOL_SOCKET,SO_ERROR,reinterpret_cast<char*>(&error),&len);
    if(error) throw std::runtime_error("Apple device service unavailable");
    int enabled=1; setsockopt(socket.fd,IPPROTO_TCP,TCP_NODELAY,reinterpret_cast<char*>(&enabled),sizeof(enabled));
    return socket;
  }
  void Transfer(SOCKET socket,std::span<std::byte> bytes,bool write) {
    auto end=std::chrono::steady_clock::now()+std::chrono::seconds(2);
    while(!bytes.empty()) {
      Check(); if(std::chrono::steady_clock::now()>=end) throw std::runtime_error("Apple service response timeout");
      if(!Ready(socket,write)) continue;
      int n=write?send(socket,reinterpret_cast<char*>(bytes.data()),static_cast<int>(bytes.size()),0):recv(socket,reinterpret_cast<char*>(bytes.data()),static_cast<int>(bytes.size()),0);
      if(n<0 && WSAGetLastError()==WSAEWOULDBLOCK) continue;
      if(n<=0) throw std::runtime_error("Apple device connection closed"); bytes=bytes.subspan(n);
    }
  }
  Plist Receive(SOCKET socket) {
    std::array<std::uint32_t,4> header{}; Transfer(socket,std::as_writable_bytes(std::span(header)),false);
    if(header[0]<16 || header[0]>1048576 || header[1]!=1 || header[2]!=8) throw std::runtime_error("invalid Apple service response");
    std::vector<std::byte> data(header[0]-16); Transfer(socket,data,false);
    return Parse({reinterpret_cast<char*>(data.data()),data.size()});
  }
  Plist Request(SOCKET socket,const std::string& fields) {
    auto xml="<?xml version=\"1.0\"?><plist version=\"1.0\"><dict><key>ClientVersionString</key><string>HearPort</string><key>ProgName</key><string>HearPort</string><key>kLibUSBMuxVersion</key><integer>3</integer>"+fields+"</dict></plist>";
    std::array<std::uint32_t,4> header{static_cast<std::uint32_t>(xml.size()+16),1,8,1};
    Transfer(socket,std::as_writable_bytes(std::span(header)),true);
    Transfer(socket,{reinterpret_cast<std::byte*>(xml.data()),xml.size()},true); return Receive(socket);
  }
  static void Success(const Plist& response,const char* operation) {
    auto number=response.dict.find(L"Number");
    if(number==response.dict.end()) throw std::runtime_error(std::string("Apple ")+operation+" response missing result");
    if(number->second.text!=L"0") throw std::runtime_error(std::string("Apple ")+operation+" failed result="+std::to_string(std::stoul(number->second.text)));
  }
  void Pump(Socket& tcp,Socket& events,std::uint32_t device) {
    Socket udp(::socket(AF_INET,SOCK_DGRAM,IPPROTO_UDP)); Nonblocking(udp.fd); auto address=Address(port);
    if(connect(udp.fd,reinterpret_cast<sockaddr*>(&address),sizeof(address))) throw std::runtime_error("USB QUIC entrance unavailable");
    auto identity_frame=peer_identity_frame;
    Transfer(tcp.fd,identity_frame,true);
    UsbPacketDecoder decoder; UsbPacketQueue outgoing;
    std::array<std::byte,65536> data{};
    std::optional<std::chrono::steady_clock::time_point> partial_since;
    ReportStatus("USB available"); if(log) log("usb_tunnel_connected");
    while(!stop) {
      fd_set read,write; FD_ZERO(&read); FD_ZERO(&write); FD_SET(tcp.fd,&read); FD_SET(udp.fd,&read); FD_SET(events.fd,&read);
      if(!outgoing.Front().empty()) FD_SET(tcp.fd,&write);
      timeval wait{0,10000}; if(select(0,&read,&write,nullptr,&wait)<0) throw std::runtime_error("USB socket failed");
      const auto now=std::chrono::steady_clock::now();
      if(outgoing.Expired(now,std::chrono::milliseconds(maximum_ms.load()))) throw std::runtime_error("USB queue deadline exceeded");
      if(partial_since && now-*partial_since>std::chrono::seconds(15)) throw std::runtime_error("USB incomplete packet timeout");
      // Before a user starts QUIC, a healthy USB entrance carries no packets.
      if(FD_ISSET(events.fd,&read) && DeviceDetached(device,Receive(events.fd))) throw std::runtime_error("USB device detached");
      if(FD_ISSET(tcp.fd,&read)) {
        int n=recv(tcp.fd,reinterpret_cast<char*>(data.data()),static_cast<int>(data.size()),0);
        if(n<=0) throw std::runtime_error(decoder.Complete()?"USB disconnected":"USB truncated packet");
        std::vector<std::vector<std::byte>> packets;
        if(!decoder.Push(std::span(data).first(n),packets)) throw std::runtime_error("USB invalid packet");
        if(decoder.Complete()) partial_since.reset();
        else if(!partial_since || !packets.empty()) partial_since=now;
        for(const auto& packet:packets) {
          const int sent=send(udp.fd,reinterpret_cast<const char*>(packet.data()),static_cast<int>(packet.size()),0);
          if(sent<0) {
            const int error=WSAGetLastError();
            if(error==WSAEWOULDBLOCK || error==WSAECONNRESET) continue;
            throw std::runtime_error("USB UDP forwarding failed");
          }
          if(static_cast<std::size_t>(sent)!=packet.size()) throw std::runtime_error("USB UDP forwarding failed");
        }
      }
      if(FD_ISSET(udp.fd,&read)) {
        int n=recv(udp.fd,reinterpret_cast<char*>(data.data()),static_cast<int>(data.size()),0);
        if(n<0) {
          const int error=WSAGetLastError();
          if(error==WSAEWOULDBLOCK || error==WSAECONNRESET) continue;
          throw std::runtime_error("USB UDP receive failed");
        }
        if(n>0 && !outgoing.Push(std::span(data).first(static_cast<std::size_t>(n)),now)) throw std::runtime_error("USB queue overflow");
      }
      if(FD_ISSET(tcp.fd,&write)) {
        auto bytes=outgoing.Front(); int n=send(tcp.fd,reinterpret_cast<const char*>(bytes.data()),static_cast<int>(bytes.size()),0);
        if(n>0) outgoing.Consume(n); else if(n==0 || WSAGetLastError()!=WSAEWOULDBLOCK) throw std::runtime_error("USB write failed");
      }
    }
  }
  bool PumpAndroid(AndroidAccessory& accessory) {
    const auto starting_close = quic_closes.load();
    const auto starting_peer_end = peer_ends.load();
    Socket udp(::socket(AF_INET,SOCK_DGRAM,IPPROTO_UDP));
    Nonblocking(udp.fd);
    auto address=Address(port);
    if(connect(udp.fd,reinterpret_cast<sockaddr*>(&address),sizeof(address)))
      throw std::runtime_error("USB QUIC entrance unavailable");
    auto identity=std::span<const std::byte>(peer_identity_frame);
    while(!identity.empty()) {
      Check();
      try {
        identity=identity.subspan(accessory.Write(identity));
      } catch(const std::system_error& error) {
        // A configured AOA interface can be present before the Android app reads it.
        if(identity.size()==peer_identity_frame.size() && TransferTimedOut(error))
          return false;
        throw std::runtime_error(std::string("Android USB identity handshake: ")+error.what());
      } catch(const std::exception& error) {
        throw std::runtime_error(std::string("Android USB identity handshake: ")+error.what());
      }
    }
    UsbPacketDecoder decoder;
    UsbPacketQueue outgoing;
    std::array<std::byte,16384> usb_data{};
    std::array<std::byte,65536> udp_data{};
    auto received_at=std::chrono::steady_clock::now();
    std::optional<std::chrono::steady_clock::time_point> partial_since;
    bool peer_started=false;
    const auto session_closed=[&] { return peer_started && quic_closes.load()!=starting_close; };
    while(!stop) {
      if(session_closed()) break;
      const auto amount=accessory.Read(usb_data);
      const auto now=std::chrono::steady_clock::now();
      if(amount) {
        std::vector<std::vector<std::byte>> packets;
        if(!decoder.Push(std::span(usb_data).first(amount),packets))
          throw std::runtime_error("Android USB invalid packet");
        if(decoder.Complete()) partial_since.reset();
        else if(!partial_since || !packets.empty()) partial_since=now;
        for(const auto& packet:packets) {
          const auto size=static_cast<int>(packet.size());
          const auto sent=send(udp.fd,reinterpret_cast<const char*>(packet.data()),size,0);
          if(sent!=size) {
            if(sent<0 && WSAGetLastError()==WSAEWOULDBLOCK) continue;
            throw std::runtime_error("Android USB UDP forwarding failed");
          }
          received_at=now;
          if(!peer_started) {
            peer_started=true;
            ReportStatus("USB available");
            if(log) log("usb_tunnel_connected transport=aoa");
          }
        }
      }
      if(now-received_at>(peer_started?std::chrono::seconds(15):std::chrono::seconds(5)) ||
         (partial_since && now-*partial_since>std::chrono::seconds(5)))
        throw std::runtime_error("Waiting for Android USB packets");
      if(outgoing.Expired(now,std::chrono::milliseconds(maximum_ms.load())))
        throw std::runtime_error("Android USB queue deadline exceeded");
      for(unsigned i=0;i<32 && Ready(udp.fd,false,0);++i) {
        const int size=recv(udp.fd,reinterpret_cast<char*>(udp_data.data()),static_cast<int>(udp_data.size()),0);
        if(size<0) {
          if(WSAGetLastError()==WSAEWOULDBLOCK || WSAGetLastError()==WSAECONNRESET) break;
          throw std::runtime_error("Android USB UDP receive failed");
        }
        if(size>0 && !outgoing.Push(std::span(udp_data).first(static_cast<std::size_t>(size)),now))
          throw std::runtime_error("Android USB queue overflow");
      }
      try {
        while(!outgoing.Front().empty() && !stop && !session_closed()) {
          if(outgoing.Expired(std::chrono::steady_clock::now(),std::chrono::milliseconds(maximum_ms.load())))
            throw std::runtime_error("Android USB queue deadline exceeded");
          outgoing.Consume(accessory.Write(outgoing.Front()));
        }
      } catch(const std::system_error& error) {
        // Forward the SessionEndAck; the peer can close AOA before QUIC.
        const bool peer_ending=peer_started && peer_ends.load()!=starting_peer_end;
        if(!session_closed() && !(peer_ending && TransferTimedOut(error))) throw;
        break;
      }
    }
    if(!stop) ReportStatus("Waiting for Android USB packets");
    return true;
  }
  void Run() {
    WSADATA data; if(WSAStartup(MAKEWORD(2,2),&data)) { ReportStatus("USB socket unavailable"); return; }
    unsigned retry=1; std::size_t rotation=0;
    while(!stop) {
      bool waiting_for_android=false;
      try {
        if(auto accessory=FindAndroidAccessory()) {
          retry=1;
          if(PumpAndroid(*accessory)) continue;
          waiting_for_android=true;
        }
      } catch(const std::exception& e) {
        if(!stop) ReportStatus(e.what());
      }
      if(stop) break;
      try {
        auto query=Connect(); auto devices=Devices(Request(query.fd,"<key>MessageType</key><string>ListDevices</string>"));
        auto events=Connect(); Success(Request(events.fd,"<key>MessageType</key><string>Listen</string>"),"Listen");
        if(!devices.empty()) {
          for(std::size_t i=0;i<devices.size() && !stop;++i) {
            try {
              auto tcp=Connect(); const auto id=devices[(rotation+i)%devices.size()];
              Success(Request(tcp.fd,"<key>MessageType</key><string>Connect</string><key>DeviceID</key><integer>"+std::to_string(id)+"</integer><key>PortNumber</key><integer>"+std::to_string(htons(52138))+"</integer>"),"Connect");
              retry=1; Pump(tcp,events,id);
            } catch(const std::exception& e) { if(!stop) ReportStatus(e.what()); }
          }
          ++rotation;
        } else ReportStatus(waiting_for_android?"Waiting for Android USB receiver":"Waiting for USB device");
        const auto until=std::chrono::steady_clock::now()+std::chrono::seconds(retry);
        while(!stop && std::chrono::steady_clock::now()<until) if(Ready(events.fd,false) && DeviceChange(devices,Receive(events.fd))) break;
      } catch(const std::exception& e) {
        if(!stop) ReportStatus(e.what());
        for(unsigned i=0;i<retry*10 && !stop;++i) std::this_thread::sleep_for(std::chrono::milliseconds(100));
      }
      retry=std::min(10u,retry*2);
    }
    WSACleanup();
  }
};
UsbTunnel::UsbTunnel():impl_(std::make_unique<Impl>()) {}
UsbTunnel::~UsbTunnel() { Stop(); }
bool UsbTunnel::Start(std::uint16_t port,std::span<const std::byte> spki_sha256,StatusHandler status,LogHandler log) {
  if(!port || spki_sha256.size()!=32 || impl_->worker.joinable()) return false;
  impl_->peer_identity_frame=EncodeUsbPeerIdentity(spki_sha256);
  impl_->port=port; impl_->status=std::move(status); impl_->log=std::move(log); impl_->stop=false;
  impl_->last_status.clear();
  impl_->worker=std::thread([this] { impl_->Run(); }); return true;
}
void UsbTunnel::SetMaximumLatency(std::chrono::milliseconds maximum) { impl_->maximum_ms=std::clamp<long long>(maximum.count(),1,60000); }
void UsbTunnel::OnQuicClosed() { ++impl_->quic_closes; }
void UsbTunnel::OnPeerEnding() { ++impl_->peer_ends; }
void UsbTunnel::Stop() { impl_->stop=true; if(impl_->worker.joinable()) impl_->worker.join(); }
}
