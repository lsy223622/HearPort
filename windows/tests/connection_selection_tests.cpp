#include <cassert>
#include "hearport/windows/connection_selection.h"
using namespace hearport::windows;
int main() {
  ConnectionSelection selection;
  assert(selection.Activate(1,PhysicalPath::network,"peer"));
  assert(selection.active()==1);
  assert(!selection.Activate(3,PhysicalPath::network,"other"));
  assert(selection.Activate(2,PhysicalPath::usb,"stranger"));
  selection.Closed(1); assert(selection.active()==2);
  assert(!selection.Activate(3,PhysicalPath::network,"peer"));
  selection.Closed(2); assert(!selection.active());
  selection.SetPinned(true);
  assert(selection.Activate(3,PhysicalPath::network,"peer"));
  assert(!selection.Activate(4,PhysicalPath::usb,"peer"));
  selection.Closed(3); assert(!selection.Activate(4,PhysicalPath::usb,"peer"));

  ConnectionSelection multiple;
  assert(multiple.SetAllowMultiple(true).empty());
  assert(multiple.Activate(1,PhysicalPath::network,"a"));
  assert(multiple.Activate(2,PhysicalPath::network,"b"));
  assert(!multiple.Activate(3,PhysicalPath::network,"b"));
  std::vector<std::uint64_t> displaced;
  assert(multiple.Activate(4,PhysicalPath::usb,"a",&displaced));
  assert(displaced == std::vector<std::uint64_t>{1});
  assert(multiple.size()==2 && multiple.active()==4);
  assert(multiple.SetAllowMultiple(false) == std::vector<std::uint64_t>{2});
  assert(multiple.size()==1 && multiple.active()==4);
  multiple.Closed(2);
  multiple.Closed(4);
  assert(!multiple.active());
  multiple.SetAllowMultiple(true);
  assert(multiple.Activate(5,PhysicalPath::network,"a"));
  assert(multiple.Activate(6,PhysicalPath::network,"b"));
  assert(multiple.SetAllowMultiple(false) == std::vector<std::uint64_t>{6});
  assert(multiple.active()==5);
}
