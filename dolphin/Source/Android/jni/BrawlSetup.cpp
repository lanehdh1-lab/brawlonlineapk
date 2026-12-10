// SPDX-License-Identifier: GPL-2.0-or-later

// Brawl Online's game setup, the native half: puts the game plugin (PPOnline.rel) on Project+'s
// SD card image and tells whether an image is Project+'s card. The launcher does the same with
// its own FAT32 writer (launcher/src/dolphin/install/sd_card.ts); here Dolphin's FatFs does it.

#include <algorithm>
#include <functional>
#include <cstdint>
#include <cstdio>
#include <string>
#include <vector>

#include <jni.h>

#include "BrawlOnline/Online/OnlineSession.h"
#include "BrawlOnline/Online/Chat.h"
#include "BrawlOnline/Online/QuickChat.h"
#include "BrawlOnline/Config/OnlineSettings.h"
#include "Common/Config/Config.h"
#include <picojson.h>
#include "jni/AndroidCommon/AndroidCommon.h"

#include <ff.h>
#include <diskio.h>

#include <fmt/format.h>
#include <fmt/ranges.h>

#include "Common/FatFsUtil.h"
#include "Common/ScopeGuard.h"
#include "Common/StringUtil.h"
#include "Core/Core.h"
#include "Core/Debugger/Debugger_SymbolMap.h"
#include "Core/PowerPC/MMU.h"
#include "Core/PowerPC/PowerPC.h"
#include "Core/System.h"

#include "BrawlOnline/Online/GameAlive.h"
#include "Common/Crypto/SHA1.h"
#include "Common/Swap.h"
#include "Core/IOS/ES/Formats.h"
#include "DiscIO/Blob.h"
#include "DiscIO/Enums.h"
#include "DiscIO/Filesystem.h"
#include "DiscIO/Volume.h"
#include "DiscIO/VolumeWii.h"

namespace
{
constexpr unsigned SECTOR = 512;

// Where the plugin goes on the card: P+'s Syriinge loads every /Project+/pf/plugins/*.rel.
constexpr const char* PLUGIN_DIRS[] = {"/Project+", "/Project+/pf", "/Project+/pf/plugins"};
constexpr const char* REPLAY_DIR = "/Project+/rp";
// P+ writes every match to /Project+/rp; a full card stalls the game (launcher bug report #48),
// so with little room left the oldest replays go.
constexpr uint64_t LOW_FREE_BYTES = 16ull * 1024 * 1024;
constexpr uint64_t PRUNED_FREE_BYTES = 32ull * 1024 * 1024;

// Results of the JNI calls: 0 is success, FatFs errors are 100 + FRESULT.
enum Result : jint
{
  OK = 0,
  CANNOT_OPEN_IMAGE = 1,
  CANNOT_OPEN_PLUGIN = 2,
  WRITE_FAILED = 3,
  NOT_PROJECT_PLUS = 4,
  FATFS_BASE = 100,
};

class FileCallbacks final : public Common::FatFsCallbacks
{
public:
  explicit FileCallbacks(FILE* file) : m_file(file) {}

  int DiskRead(u8, u8* buff, u32 sector, unsigned int count) override
  {
    if (fseeko(m_file, static_cast<off_t>(sector) * SECTOR, SEEK_SET) != 0)
      return RES_ERROR;
    return fread(buff, SECTOR, count, m_file) == count ? RES_OK : RES_ERROR;
  }

  int DiskWrite(u8, const u8* buff, u32 sector, unsigned int count) override
  {
    if (fseeko(m_file, static_cast<off_t>(sector) * SECTOR, SEEK_SET) != 0)
      return RES_ERROR;
    return fwrite(buff, SECTOR, count, m_file) == count ? RES_OK : RES_ERROR;
  }

  int DiskIOCtl(u8, u8 cmd, void* buff) override
  {
    switch (cmd)
    {
    case CTRL_SYNC:
      return fflush(m_file) == 0 ? RES_OK : RES_ERROR;
    case GET_SECTOR_COUNT:
    {
      if (fseeko(m_file, 0, SEEK_END) != 0)
        return RES_ERROR;
      *static_cast<LBA_t*>(buff) = static_cast<LBA_t>(ftello(m_file) / SECTOR);
      return RES_OK;
    }
    case GET_SECTOR_SIZE:
      *static_cast<WORD*>(buff) = SECTOR;
      return RES_OK;
    case GET_BLOCK_SIZE:
      *static_cast<DWORD*>(buff) = 1;
      return RES_OK;
    default:
      return RES_OK;
    }
  }

private:
  FILE* m_file;
};

jint FatError(FRESULT r)
{
  return FATFS_BASE + static_cast<jint>(r);
}

// Makes `path` (one level at a time, so each parent exists).
FRESULT MakeDir(const char* path)
{
  const FRESULT r = f_mkdir(path);
  return r == FR_EXIST ? FR_OK : r;
}

// Deletes the oldest of P+'s replays (`rp_YYMMDD_HHMM_SS.bin`, so by name is by date) until
// PRUNED_FREE_BYTES are free, when fewer than LOW_FREE_BYTES are.
void PruneReplays()
{
  const auto free_bytes = [&]() -> uint64_t {
    DWORD free_clusters = 0;
    FATFS* out = nullptr;
    if (f_getfree("", &free_clusters, &out) != FR_OK)
      return UINT64_MAX;
    return static_cast<uint64_t>(free_clusters) * out->csize * SECTOR;
  };
  if (free_bytes() >= LOW_FREE_BYTES)
    return;

  std::vector<std::string> names;
  DIR dir;
  if (f_opendir(&dir, REPLAY_DIR) != FR_OK)
    return;
  FILINFO info;
  while (f_readdir(&dir, &info) == FR_OK && info.fname[0] != 0)
  {
    const std::string name = info.fname;
    // rp_YYMMDD_HHMM_SS.bin
    if (name.size() == 21 && name.compare(0, 3, "rp_") == 0 && name.compare(17, 4, ".bin") == 0)
      names.push_back(name);
  }
  f_closedir(&dir);
  std::sort(names.begin(), names.end());
  for (const std::string& name : names)
  {
    if (free_bytes() >= PRUNED_FREE_BYTES)
      break;
    f_unlink((std::string(REPLAY_DIR) + "/" + name).c_str());
  }
}

jint WritePlugin(FILE* image, const std::string& plugin_path, const std::string& sd_path)
{
  FILE* plugin = fopen(plugin_path.c_str(), "rb");
  if (!plugin)
    return CANNOT_OPEN_PLUGIN;
  Common::ScopeGuard close_plugin{[&] { fclose(plugin); }};

  jint result = OK;
  FileCallbacks callbacks(image);
  Common::RunInFatFsContext(callbacks, [&] {
    FATFS fs{};
    FRESULT r = f_mount(&fs, "", 1);
    if (r != FR_OK)
    {
      result = FatError(r);
      return;
    }
    Common::ScopeGuard unmount{[] { f_unmount(""); }};

    // Only Project+'s card gets the plugin: a blank card (Dolphin's own) has no /Project+.
    FILINFO info;
    if (f_stat("/Project+", &info) != FR_OK || !(info.fattrib & AM_DIR))
    {
      result = NOT_PROJECT_PLUS;
      return;
    }

    for (const char* dir : PLUGIN_DIRS)
    {
      r = MakeDir(dir);
      if (r != FR_OK)
      {
        result = FatError(r);
        return;
      }
    }

    PruneReplays();

    FIL dst;
    r = f_open(&dst, sd_path.c_str(), FA_CREATE_ALWAYS | FA_WRITE);
    if (r != FR_OK)
    {
      result = FatError(r);
      return;
    }
    std::vector<uint8_t> buffer(64 * 1024);
    size_t read;
    while ((read = fread(buffer.data(), 1, buffer.size(), plugin)) > 0)
    {
      UINT written = 0;
      r = f_write(&dst, buffer.data(), static_cast<UINT>(read), &written);
      if (r != FR_OK || written != read)
      {
        f_close(&dst);
        result = r != FR_OK ? FatError(r) : WRITE_FAILED;
        return;
      }
    }
    r = f_close(&dst);
    if (r != FR_OK)
      result = FatError(r);
  });
  return result;
}

jint CheckProjectPlus(FILE* image)
{
  jint result = NOT_PROJECT_PLUS;
  FileCallbacks callbacks(image);
  Common::RunInFatFsContext(callbacks, [&] {
    FATFS fs{};
    if (f_mount(&fs, "", 1) != FR_OK)
      return;
    Common::ScopeGuard unmount{[] { f_unmount(""); }};
    FILINFO info;
    if (f_stat("/Project+", &info) == FR_OK && (info.fattrib & AM_DIR))
      result = OK;
  });
  return result;
}
}  // namespace

extern "C" {

/** Writes `pluginPath` to `sdPath` (a path on the card) in the SD card image `imagePath`. */
JNIEXPORT jint JNICALL Java_org_dolphinemu_dolphinemu_features_brawlonline_setup_BrawlSetupNative_installPlugin(
    JNIEnv* env, jclass, jstring j_image, jstring j_plugin, jstring j_sd_path)
{
  const std::string image_path = GetJString(env, j_image);
  FILE* image = fopen(image_path.c_str(), "r+b");
  if (!image)
    return CANNOT_OPEN_IMAGE;
  Common::ScopeGuard close_image{[&] { fclose(image); }};
  return WritePlugin(image, GetJString(env, j_plugin), GetJString(env, j_sd_path));
}

/** OK (0) when the image is a FAT card with a /Project+ folder. */
JNIEXPORT jint JNICALL Java_org_dolphinemu_dolphinemu_features_brawlonline_setup_BrawlSetupNative_checkProjectPlusCard(
    JNIEnv* env, jclass, jstring j_image)
{
  FILE* image = fopen(GetJString(env, j_image).c_str(), "rb");
  if (!image)
    return CANNOT_OPEN_IMAGE;
  Common::ScopeGuard close_image{[&] { fclose(image); }};
  return CheckProjectPlus(image);
}

/**
 * Where the game's CPU is: PC, LR, the PowerPC call stack (return addresses from the stack's back
 * chain) and the scene, read with the CPU held. For the diagnostic report, taken when the player
 * leaves a game (a frozen game shows the loop it is stuck in). Empty when no game runs.
 */
JNIEXPORT jstring JNICALL Java_org_dolphinemu_dolphinemu_features_brawlonline_setup_BrawlSetupNative_cpuSnapshot(
    JNIEnv* env, jclass)
{
  Core::System& system = Core::System::GetInstance();
  if (!Core::IsRunning(system))
    return ToJString(env, "");
  std::string out;
  {
    Core::CPUThreadGuard guard(system);
    const PowerPC::PowerPCState& ppc = system.GetPPCState();
    out += fmt::format("PC {:08x} LR {:08x} r1 {:08x} r3 {:08x} r4 {:08x} r31 {:08x}\n", ppc.pc,
                       LR(ppc), ppc.gpr[1], ppc.gpr[3], ppc.gpr[4], ppc.gpr[31]);
    std::vector<Dolphin_Debugger::CallstackEntry> stack;
    if (Dolphin_Debugger::GetCallstack(guard, stack))
    {
      for (size_t i = 0; i < stack.size() && i < 24; i++)
        out += fmt::format("  {:08x} {}\n", stack[i].vAddress, StripWhitespace(stack[i].Name));
    }
    else
    {
      out += "  (no call stack)\n";
    }
    // gfSceneManager (0x805A0060): +0x10 the sequence; its first word is its name (boot_menu.cpp).
    auto readName = [&](u32 ptr) -> std::string {
      if (!PowerPC::MMU::HostIsRAMAddress(guard, ptr))
        return "";
      const u32 name = PowerPC::MMU::HostRead<u32>(guard, ptr);
      if (!PowerPC::MMU::HostIsRAMAddress(guard, name))
        return "";
      std::string str;
      for (u32 i = 0; i < 40; i++)
      {
        const u8 c = PowerPC::MMU::HostRead<u8>(guard, name + i);
        if (c == 0 || c < 0x20 || c > 0x7e)
          break;
        str.push_back(static_cast<char>(c));
      }
      return str;
    };
    // P+'s CompressPAC.asm: its hook at 0x80015CAC (a branch into the code handler's codes when
    // the codeset is in), its forced-compression op at 0x8084CB10 and the ".pcs" -> ".pac" name at
    // 0x80B0A650 (both in modules, there only when loaded). A vanilla word at 0x80015CAC means
    // the hook is missing: an uncompressed costume from the disc is then taken as compressed.
    for (u32 a : {0x80015CA8u, 0x80015CACu, 0x80015CB0u, 0x80015D24u, 0x8084CB10u, 0x80B0A650u})
    {
      if (PowerPC::MMU::HostIsRAMAddress(guard, a))
      {
        const u32 w = PowerPC::MMU::HostRead<u32>(guard, a);
        out += fmt::format("  word {:08x}: {:08x}{}\n", a, w, (w >> 26) == 18 ? " (branch)" : "");
      }
    }
    const u32 mgr = PowerPC::MMU::HostRead<u32>(guard, 0x805A0060);
    if (PowerPC::MMU::HostIsRAMAddress(guard, mgr))
    {
      out += "Sequence: " + readName(PowerPC::MMU::HostRead<u32>(guard, mgr + 0x10)) + "\n";
    }
  }
  return ToJString(env, out);
}

/** The game counts as running for the server (Online/GameAlive.h) while the player is on the
 * Brawl Online screen with the game paused behind it. */
JNIEXPORT void JNICALL Java_org_dolphinemu_dolphinemu_features_brawlonline_setup_BrawlSetupNative_keepAlive(
    JNIEnv*, jclass)
{
  Online::GameAlive::Beat();
}

/**
 * Whether a disc image is an unmodified NTSC-U Brawl, as the desktop launcher decides it
 * (DolphinTool gamedata, launcher/src/dolphin/brawl_disc.ts), quickly: the game data from the game
 * partition's place and its TMD, and whether the TMD's H3 table matches (no full block check).
 * A changed disc has another TMD. Also the sizes of the costume files P+ reads from the disc
 * (P+'s card does not have them), which a modded image changes. One "key: value" per line.
 */
JNIEXPORT jstring JNICALL Java_org_dolphinemu_dolphinemu_features_brawlonline_setup_BrawlSetupNative_discCheck(
    JNIEnv* env, jclass, jstring j_path)
{
  std::string out;
  const std::unique_ptr<DiscIO::Volume> volume = DiscIO::CreateVolume(GetJString(env, j_path));
  if (!volume || !DiscIO::IsDisc(volume->GetVolumeType()))
    return ToJString(env, "error: not a disc image Dolphin can read\n");
  const std::string game_id = volume->GetGameID();
  out += "game_id: " + game_id + "\n";
  if (const std::optional<u16> revision = volume->GetRevision())
    out += fmt::format("revision: {}\n", *revision);
  if (volume->GetVolumeType() != DiscIO::Platform::WiiDisc)
    return ToJString(env, out + "error: not a Wii disc\n");
  const DiscIO::Partition partition = volume->GetGamePartition();
  const std::vector<u8>& tmd = volume->GetTMD(partition).GetBytes();
  const bool h3_ok = volume->HasWiiHashes() && volume->CheckH3TableIntegrity(partition);
  out += fmt::format("data_offset: {:#x}\nh3_ok: {}\n", partition.offset, h3_ok);
  if (!tmd.empty())
  {
    const auto context = Common::SHA1::CreateContext();
    const std::string_view tag = "game-data-v1\n";
    context->Update(reinterpret_cast<const u8*>(tag.data()), tag.size());
    context->Update(reinterpret_cast<const u8*>(game_id.data()), game_id.size());
    const u64 offset_be = Common::swap64(partition.offset);
    context->Update(reinterpret_cast<const u8*>(&offset_be), sizeof(offset_be));
    context->Update(tmd.data(), tmd.size());
    const Common::SHA1::Digest digest = context->Finish();
    out += fmt::format("game_data: {:02x}\n", fmt::join(digest, ""));
  }
  if (const DiscIO::FileSystem* fs = volume->GetFileSystem(partition))
  {
    for (const char* f : {"fighter/fox/FitFox04.pac", "fighter/fox/FitFox00.pac",
                          "fighter/koopa/FitKoopa00.pac", "fighter/koopa/FitKoopa00.pcs",
                          "fighter/mario/FitMario00.pac"})
    {
      const std::unique_ptr<DiscIO::FileInfo> info = fs->FindFileInfo(f);
      out += fmt::format("file {}: {}\n", f, info ? std::to_string(info->GetSize()) : "missing");
    }

    // The first bytes of costume files as DiscIO reads them (retail .pac starts with "ARC\0"),
    // where they sit in the partition and in the image file, and whether their 32 KiB blocks
    // pass the disc's own hashes. Bad blocks mean the image file is damaged there.
    out += fmt::format("blob_type: {}\nraw_size: {}\ndata_size: {}\n",
                       static_cast<int>(volume->GetBlobType()), volume->GetRawSize(),
                       volume->GetDataSize());
    constexpr u64 BLOCK = DiscIO::VolumeWii::BLOCK_DATA_SIZE;
    for (const char* f : {"fighter/captain/FitCaptain00.pac", "fighter/fox/FitFox04.pac",
                          "fighter/fox/FitFox00.pac", "fighter/koopa/FitKoopa00.pac",
                          "fighter/mario/FitMario00.pac", "fighter/kirby/FitKirby00.pac"})
    {
      const std::unique_ptr<DiscIO::FileInfo> info = fs->FindFileInfo(f);
      if (!info)
        continue;
      u8 head[8]{};
      const bool read_ok = volume->Read(info->GetOffset(), sizeof(head), head, partition);
      const u64 first = info->GetOffset() / BLOCK;
      const u64 last = (info->GetOffset() + std::max<u64>(info->GetSize(), 1) - 1) / BLOCK;
      u64 bad = 0;
      for (u64 b = first; b <= last; ++b)
        bad += volume->CheckBlockIntegrity(b, partition) ? 0 : 1;
      out += fmt::format("head {}: {} {:02x} arc={} part_off={:#x} raw_off={:#x} blocks={} bad={}\n",
                         f, read_ok ? "read" : "READ-FAILED", fmt::join(head, ""),
                         read_ok && head[0] == 'A' && head[1] == 'R' && head[2] == 'C' && head[3] == 0,
                         info->GetOffset(),
                         volume->PartitionOffsetToRawOffset(info->GetOffset(), partition),
                         last - first + 1, bad);
    }

    // A map of the whole image: every file's first block, grouped by 256 MiB of the image file.
    // Bad blocks that start at one point and continue mean the copy is damaged or cut off there.
    std::vector<std::pair<u64, u32>> files;  // partition offset, size
    std::function<void(const DiscIO::FileInfo&)> walk = [&](const DiscIO::FileInfo& dir) {
      for (const DiscIO::FileInfo& e : dir)
      {
        if (e.IsDirectory())
          walk(e);
        else if (e.GetSize() != 0)
          files.emplace_back(e.GetOffset(), e.GetSize());
      }
    };
    walk(fs->GetRoot());
    std::sort(files.begin(), files.end());
    constexpr u64 BUCKET = 256ull << 20;
    std::vector<std::pair<u32, u32>> buckets;  // checked, bad
    u64 last_block = ~0ull;
    u64 first_bad_raw = 0;
    for (const auto& [offset, size] : files)
    {
      const u64 block = offset / BLOCK;
      if (block == last_block)
        continue;
      last_block = block;
      const u64 raw = volume->PartitionOffsetToRawOffset(offset, partition);
      const size_t i = raw / BUCKET;
      if (buckets.size() <= i)
        buckets.resize(i + 1);
      buckets[i].first++;
      if (!volume->CheckBlockIntegrity(block, partition))
      {
        buckets[i].second++;
        if (first_bad_raw == 0)
          first_bad_raw = raw;
      }
    }
    out += fmt::format("files: {}\nfirst_bad_raw: {:#x}\n", files.size(), first_bad_raw);
    for (size_t i = 0; i < buckets.size(); ++i)
    {
      if (buckets[i].first != 0)
        out += fmt::format("map {:5}-{:5} MiB: checked {} bad {}\n", i * 256, i * 256 + 256,
                           buckets[i].first, buckets[i].second);
    }
  }
  return ToJString(env, out);
}

/**
 * Bytes of the image file at a raw offset, as Dolphin's disc reader returns them (the same reader
 * the emulated drive uses). Compared with Java's own read of the file to tell a damaged image from
 * a reader that goes wrong at large offsets. Empty when the read fails.
 */
JNIEXPORT jbyteArray JNICALL Java_org_dolphinemu_dolphinemu_features_brawlonline_setup_BrawlSetupNative_rawRead(
    JNIEnv* env, jclass, jstring j_path, jlong offset, jint length)
{
  std::vector<u8> buf;
  const std::unique_ptr<DiscIO::BlobReader> reader = DiscIO::CreateBlobReader(GetJString(env, j_path));
  if (reader && length > 0 && offset >= 0)
  {
    buf.resize(static_cast<size_t>(length));
    if (!reader->Read(static_cast<u64>(offset), buf.size(), buf.data()))
      buf.clear();
  }
  jbyteArray out = env->NewByteArray(static_cast<jsize>(buf.size()));
  env->SetByteArrayRegion(out, 0, static_cast<jsize>(buf.size()), reinterpret_cast<const jbyte*>(buf.data()));
  return out;
}

/** The online session backend matches are handed to ("" when none is registered). */
JNIEXPORT jstring JNICALL Java_org_dolphinemu_dolphinemu_features_brawlonline_setup_BrawlSetupNative_sessionBackend(
    JNIEnv* env, jclass)
{
  return ToJString(env, Online::Session::BackendName());
}

/**
 * The online chat for the app's chat panel: the room's or the match's group as JSON
 * ({"serial", "active", "title", "disabled", "members": [...], "lines": [...]}), or "" when
 * `known_serial` is still current.
 */
JNIEXPORT jstring JNICALL Java_org_dolphinemu_dolphinemu_features_brawlonline_setup_BrawlSetupNative_chatView(
    JNIEnv* env, jclass, jlong known_serial)
{
  const std::optional<Online::Chat::View> view = Online::Chat::GetView(static_cast<u64>(known_serial));
  if (!view)
    return ToJString(env, "");
  picojson::object o;
  o["serial"] = picojson::value(static_cast<double>(view->serial));
  o["active"] = picojson::value(view->active);
  o["room"] = picojson::value(view->room);
  o["title"] = picojson::value(view->title);
  o["group"] = picojson::value(static_cast<double>(view->group_number));
  o["disabled"] = picojson::value(Config::Get(Config::ONLINE_DISABLE_CHAT));
  picojson::array members;
  for (const auto& m : view->members)
  {
    picojson::object j;
    j["name"] = picojson::value(m.name);
    j["code"] = picojson::value(m.code);
    j["me"] = picojson::value(m.is_me);
    j["color"] = picojson::value(static_cast<double>(m.color));
    members.emplace_back(std::move(j));
  }
  o["members"] = picojson::value(std::move(members));
  picojson::array lines;
  for (const auto& l : view->lines)
  {
    picojson::object j;
    j["id"] = picojson::value(static_cast<double>(l.id));
    j["kind"] = picojson::value(l.kind == Online::Chat::Line::Kind::Own     ? "own" :
                                l.kind == Online::Chat::Line::Kind::Message ? "message" :
                                                                               "system");
    j["name"] = picojson::value(Online::Chat::IsHidden(l.uid) ? std::string() : l.name);
    j["text"] = picojson::value(Online::Chat::IsHidden(l.uid) ? std::string("(ignored)") : l.text);
    j["color"] = picojson::value(static_cast<double>(l.color));
    lines.emplace_back(std::move(j));
  }
  o["lines"] = picojson::value(std::move(lines));
  return ToJString(env, picojson::value(std::move(o)).serialize());
}

/** Sends a chat message: "sent", "empty", "no-group", "no-readers" or "too-fast". */
JNIEXPORT jstring JNICALL Java_org_dolphinemu_dolphinemu_features_brawlonline_setup_BrawlSetupNative_chatSend(
    JNIEnv* env, jclass, jstring j_text)
{
  switch (Online::Chat::Send(GetJString(env, j_text)))
  {
  case Online::Chat::SendResult::Sent:
    return ToJString(env, "sent");
  case Online::Chat::SendResult::Empty:
    return ToJString(env, "empty");
  case Online::Chat::SendResult::NoGroup:
    return ToJString(env, "no-group");
  case Online::Chat::SendResult::NoReaders:
    return ToJString(env, "no-readers");
  case Online::Chat::SendResult::TooFast:
    return ToJString(env, "too-fast");
  }
  return ToJString(env, "");
}

/** The quick-chat messages (launcher's quick-chat.json), newline-separated; empty ones dropped. */
JNIEXPORT jstring JNICALL Java_org_dolphinemu_dolphinemu_features_brawlonline_setup_BrawlSetupNative_quickChat(
    JNIEnv* env, jclass)
{
  std::string out;
  for (const std::string& m : Online::QuickChat::GetMessages())
  {
    if (!m.empty())
      out += m + "\n";
  }
  return ToJString(env, out);
}
}
