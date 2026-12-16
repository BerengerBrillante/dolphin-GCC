// Copyright 2022 Dolphin Emulator Project
// Licensed under GPLv2+
// Refer to the license.txt file included.

#include <chrono>
#include <string>
#include <vector>

#include <jni.h>

#include "Common/FileUtil.h"
#include "Common/IniFile.h"
#include "Core/FreeLookManager.h"
#include "Core/HW/GBAPad.h"
#include "Core/HW/GCKeyboard.h"
#include "Core/HW/GCPad.h"
#include "Core/HW/GCPadEmu.h"
#include "Core/HW/Wiimote.h"
#include "Core/HW/WiimoteEmu/WiimoteEmu.h"
#include "Core/HotkeyManager.h"
#include "InputCommon/ControllerInterface/ControllerInterface.h"
#include "InputCommon/ControllerInterface/MappingCommon.h"
#include "jni/AndroidCommon/AndroidCommon.h"

// Like InputConfig::SaveConfig, but leaves the saved mappings of certain ports as they are.
template <typename T>
static void SaveConfigExcept(InputConfig* config, JNIEnv* env, jbooleanArray j_skipped)
{
  jboolean* const skipped_elements = env->GetBooleanArrayElements(j_skipped, nullptr);
  const std::vector<bool> skipped_ports(skipped_elements,
                                        skipped_elements + env->GetArrayLength(j_skipped));
  env->ReleaseBooleanArrayElements(j_skipped, skipped_elements, JNI_ABORT);

  const std::string path = File::GetUserPath(D_CONFIG_IDX) + config->GetIniName() + ".ini";

  Common::IniFile ini;
  ini.Load(path);

  for (int i = 0; i < config->GetControllerCount(); ++i)
  {
    ControllerEmu::EmulatedController* const controller = config->GetController(i);
    const bool skipped = static_cast<size_t>(i) < skipped_ports.size() && skipped_ports[i];

    if (!skipped)
    {
      controller->SaveConfig(ini.GetOrCreateSection(controller->GetName()));
    }
    else if (i == 0 && !ini.Exists(controller->GetName()))
    {
      // Nothing has been saved yet. InputConfig::LoadConfig only uses the default mapping if the
      // whole file is missing, so it has to be in the file that we're about to create.
      T default_controller(0);
      default_controller.LoadDefaults(g_controller_interface);
      default_controller.SaveConfig(ini.GetOrCreateSection(controller->GetName()));
    }
  }

  ini.Save(path);
}

extern "C" {

JNIEXPORT jstring JNICALL
Java_org_dolphinemu_dolphinemu_features_input_model_MappingCommon_getExpressionForControl(
    JNIEnv* env, jclass, jstring j_control, jstring j_device, jstring j_default_device)
{
  ciface::Core::DeviceQualifier device_qualifier, default_device_qualifier;
  device_qualifier.FromString(GetJString(env, j_device));
  default_device_qualifier.FromString(GetJString(env, j_default_device));

  return ToJString(env, ciface::MappingCommon::GetExpressionForControl(GetJString(env, j_control),
                                                                       device_qualifier,
                                                                       default_device_qualifier));
}

JNIEXPORT void JNICALL Java_org_dolphinemu_dolphinemu_features_input_model_MappingCommon_save(
    JNIEnv* env, jclass, jbooleanArray j_gc_pads, jbooleanArray j_wiimotes)
{
  SaveConfigExcept<GCPad>(Pad::GetConfig(), env, j_gc_pads);

  Pad::GetGBAConfig()->SaveConfig();
  Keyboard::GetConfig()->SaveConfig();
  SaveConfigExcept<WiimoteEmu::Wiimote>(Wiimote::GetConfig(), env, j_wiimotes);
  HotkeyManagerEmu::GetConfig()->SaveConfig();
  FreeLook::GetInputConfig()->SaveConfig();
}
};
