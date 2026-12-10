#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <setupapi.h>
#include <usb.h>
#include <winusb.h>

#include "android_accessory.h"

#include <algorithm>
#include <array>
#include <utility>
#include <stdexcept>
#include <string>
#include <string_view>
#include <system_error>
#include <vector>

namespace hearport::windows {
namespace {

// Register this interface GUID only for the selected Android device.
constexpr GUID kHearPortInterface{0x8fe8657c, 0x4d45, 0x46f0, {0x83, 0xea, 0x76, 0x8c, 0x4c, 0x88, 0xb3, 0x5f}};

class DeviceList {
 public:
  explicit DeviceList(const GUID& guid)
      : handle(SetupDiGetClassDevsW(&guid, nullptr, nullptr, DIGCF_PRESENT | DIGCF_DEVICEINTERFACE)) {}
  ~DeviceList() { if (handle != INVALID_HANDLE_VALUE) SetupDiDestroyDeviceInfoList(handle); }
  HDEVINFO handle;
};

std::vector<std::wstring> Paths(const GUID& guid) {
  DeviceList list(guid);
  if (list.handle == INVALID_HANDLE_VALUE) return {};
  std::vector<std::wstring> result;
  for (DWORD index = 0; index < 128; ++index) {
    SP_DEVICE_INTERFACE_DATA item{};
    item.cbSize = sizeof(item);
    if (!SetupDiEnumDeviceInterfaces(list.handle, nullptr, &guid, index, &item)) break;
    DWORD length = 0;
    SetupDiGetDeviceInterfaceDetailW(list.handle, &item, nullptr, 0, &length, nullptr);
    if (length < sizeof(SP_DEVICE_INTERFACE_DETAIL_DATA_W) || length > 32768) continue;
    std::vector<std::byte> memory(length);
    auto* detail = reinterpret_cast<SP_DEVICE_INTERFACE_DETAIL_DATA_W*>(memory.data());
    detail->cbSize = sizeof(*detail);
    if (SetupDiGetDeviceInterfaceDetailW(list.handle, &item, detail, length, nullptr, nullptr))
      result.emplace_back(detail->DevicePath);
  }
  return result;
}

class UsbHandle {
 public:
  explicit UsbHandle(const std::wstring& path)
      : device(CreateFileW(path.c_str(), GENERIC_READ | GENERIC_WRITE,
            FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr, OPEN_EXISTING, FILE_FLAG_OVERLAPPED, nullptr)) {
    if (device != INVALID_HANDLE_VALUE && !WinUsb_Initialize(device, &handle)) handle = nullptr;
  }

  ~UsbHandle() {
    if (handle) WinUsb_Free(handle);
    if (device != INVALID_HANDLE_VALUE) CloseHandle(device);
  }

  UsbHandle(const UsbHandle&) = delete;
  UsbHandle& operator=(const UsbHandle&) = delete;

  HANDLE device;
  WINUSB_INTERFACE_HANDLE handle = nullptr;
};

bool AccessoryId(const USB_DEVICE_DESCRIPTOR& descriptor) {
  return descriptor.idVendor == 0x18d1 &&
      (descriptor.idProduct == 0x2d00 || descriptor.idProduct == 0x2d01);
}

bool AndroidDebugInterface(WINUSB_INTERFACE_HANDLE handle) {
  USB_INTERFACE_DESCRIPTOR descriptor{};
  return WinUsb_QueryInterfaceSettings(handle, 0, &descriptor) &&
      descriptor.bInterfaceClass == 0xff && descriptor.bInterfaceSubClass == 0x42 &&
      descriptor.bInterfaceProtocol == 1;
}

bool Control(WINUSB_INTERFACE_HANDLE handle, UCHAR type, UCHAR request, USHORT index,
             std::span<UCHAR> data, ULONG expected) {
  WINUSB_SETUP_PACKET setup{type, request, 0, index, static_cast<USHORT>(data.size())};
  ULONG transferred = 0;
  return WinUsb_ControlTransfer(handle, setup, data.data(), static_cast<ULONG>(data.size()),
                                &transferred, nullptr) && transferred == expected;
}

bool EnterAccessoryMode(WINUSB_INTERFACE_HANDLE handle) {
  std::array<UCHAR, 2> protocol{};
  if (!Control(handle, 0xc0, 51, 0, protocol, 2) || (protocol[0] == 0 && protocol[1] == 0)) return false;
  constexpr std::array<std::string_view, 4> metadata{"HearPort", "HearPort Audio", "HearPort PC audio", "1"};
  for (USHORT id = 0; id < metadata.size(); ++id) {
    std::vector<UCHAR> field(metadata[id].begin(), metadata[id].end());
    field.push_back(0);
    if (!Control(handle, 0x40, 52, id, field, static_cast<ULONG>(field.size()))) return false;
  }
  return Control(handle, 0x40, 53, 0, {}, 0);
}

class BulkAccessory final : public AndroidAccessory {
 public:
  BulkAccessory(std::unique_ptr<UsbHandle> usb, UCHAR input, UCHAR output)
      : usb_(std::move(usb)), input_(input), output_(output) {
    ULONG read_timeout = 4;
    ULONG write_timeout = 100;
    if (!WinUsb_SetPipePolicy(usb_->handle, input_, PIPE_TRANSFER_TIMEOUT, sizeof(read_timeout), &read_timeout) ||
        !WinUsb_SetPipePolicy(usb_->handle, output_, PIPE_TRANSFER_TIMEOUT, sizeof(write_timeout), &write_timeout))
      throw std::runtime_error("Android USB timeouts unavailable");
  }

  std::size_t Read(std::span<std::byte> buffer) override {
    ULONG count = 0;
    if (WinUsb_ReadPipe(usb_->handle, input_, reinterpret_cast<PUCHAR>(buffer.data()),
                        static_cast<ULONG>(buffer.size()), &count, nullptr)) return count;
    const auto error = GetLastError();
    if (error == ERROR_SEM_TIMEOUT || error == ERROR_TIMEOUT) return 0;
    throw std::runtime_error("Android USB read failed (Win32 " + std::to_string(error) + ")");
  }

  std::size_t Write(std::span<const std::byte> bytes) override {
    ULONG count = 0;
    const auto size = static_cast<ULONG>(std::min<std::size_t>(bytes.size(), 16'384));
    if (!WinUsb_WritePipe(usb_->handle, output_, reinterpret_cast<PUCHAR>(const_cast<std::byte*>(bytes.data())),
                         size, &count, nullptr)) {
      const auto error = GetLastError();
      throw std::system_error(static_cast<int>(error), std::system_category(),
                              "Android USB write failed (Win32 " + std::to_string(error) +
                              ", bytes " + std::to_string(size) + ")");
    }
    if (count == 0) throw std::runtime_error("Android USB write transferred zero bytes");
    return count;
  }

 private:
  std::unique_ptr<UsbHandle> usb_;
  UCHAR input_;
  UCHAR output_;
};

}  // namespace

std::unique_ptr<AndroidAccessory> FindAndroidAccessory() {
  const auto paths = Paths(kHearPortInterface);
  // An accessory may already be in AOA mode when the sender starts.
  for (const auto& path : paths) {
    auto usb = std::make_unique<UsbHandle>(path);
    if (!usb->handle) continue;
    USB_DEVICE_DESCRIPTOR descriptor{};
    ULONG count = 0;
    if (!WinUsb_GetDescriptor(usb->handle, USB_DEVICE_DESCRIPTOR_TYPE, 0, 0,
                              reinterpret_cast<PUCHAR>(&descriptor), sizeof(descriptor), &count) ||
        count != sizeof(descriptor) || !AccessoryId(descriptor) ||
        AndroidDebugInterface(usb->handle)) continue;
    USB_INTERFACE_DESCRIPTOR setting{};
    if (!WinUsb_QueryInterfaceSettings(usb->handle, 0, &setting)) continue;
    UCHAR input = 0, output = 0;
    for (UCHAR index = 0; index < setting.bNumEndpoints; ++index) {
      WINUSB_PIPE_INFORMATION pipe{};
      if (!WinUsb_QueryPipe(usb->handle, 0, index, &pipe) || pipe.PipeType != UsbdPipeTypeBulk) continue;
      if (USB_ENDPOINT_DIRECTION_IN(pipe.PipeId)) input = pipe.PipeId;
      else output = pipe.PipeId;
    }
    if (input && output) return std::make_unique<BulkAccessory>(std::move(usb), input, output);
  }

  for (const auto& path : paths) {
    UsbHandle usb(path);
    if (!usb.handle) continue;
    USB_DEVICE_DESCRIPTOR descriptor{};
    ULONG count = 0;
    if (WinUsb_GetDescriptor(usb.handle, USB_DEVICE_DESCRIPTOR_TYPE, 0, 0,
                            reinterpret_cast<PUCHAR>(&descriptor), sizeof(descriptor), &count) &&
        count == sizeof(descriptor) && !AccessoryId(descriptor) && EnterAccessoryMode(usb.handle))
      break;
  }
  return {};
}

}  // namespace hearport::windows
