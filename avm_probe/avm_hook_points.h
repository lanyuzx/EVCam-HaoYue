#pragma once
// Hook point catalog for the 23-model VF11-A2 / IHU518G head unit (Android 9).
//
// This header is the single place for the vendor symbols, vtable slots, struct
// offsets, sockets, properties and vehicle signals that EVCam uses (or may use)
// to coexist with the native AVM / reverse camera stack.
//
// All names are the *mangled* names exported by the vendor libraries; resolve
// them with dlsym() and patch the GOT/vtable slot as described in
// docs/23款VF11-A2_AVM_HOOK.md.

#include <cstddef>
#include <cstdint>

namespace evcam_avm {

// ---------------------------------------------------------------------------
// EVCam data plane
// ---------------------------------------------------------------------------
constexpr const char* kClientSocket = "evcam_avm";   // EVCam abstract socket
constexpr const char* kStateSocket = "evcam_avm_state";  // vehicle state socket
constexpr const char* kVendorSocket = "ecarx_avm";   // vendor control socket
constexpr uint32_t kMagic = 0x45564331;              // 40-byte wire header
constexpr uint32_t kStateMagic = 0x45565354;         // 'EVST' 24-byte state record
constexpr uint32_t kStateVersion = 1;
constexpr uint32_t kCamWidth = 1280;
constexpr uint32_t kCamHeight = 800;
constexpr uint32_t kBannerWidth = 5120;
constexpr uint32_t kBannerHeight = 800;
constexpr uint32_t kYuyv = 0x56595559;               // 'YUYV'
constexpr uint32_t kYuy2 = 20;                       // HAL_PIXEL_FORMAT_YCbCr_422_I
// 发送节流：原厂 AVM 送图约 12~15fps，这里取 66ms（约 15fps）。
// 之前 100ms 只出 10fps，实测采集端实际只有 8.4fps，四路预览明显偏卡。
// 66ms 仍低于原厂送图速率，不会积压；太高会丢帧，太低则浪费 CPU。
constexpr int kSendIntervalMs = 66;                  // ~15 fps

// EVCam camera id -> banner lane. 2026-11-27 机位重排：
// 前→右、右→左、左→前，后不变。
//   cam0 back  <- lane0 (rear)
//   cam1 right <- lane1 (old front)
//   cam2 left  <- lane2 (old right)
//   cam3 front <- lane3 (old left)
constexpr int kLaneForCam[4] = {0, 1, 2, 3};

// LiteCameraFrame::getImgBuffer() return value (0x40 bytes).
constexpr size_t kImgBufferSize = 0x40;
constexpr size_t kImgOffWidth = 0x00;
constexpr size_t kImgOffHeight = 0x04;
constexpr size_t kImgOffStride = 0x08;   // pixels per row on this unit
constexpr size_t kImgOffFormat = 0x10;
constexpr size_t kImgOffMid = 0x28;
constexpr size_t kImgOffSize = 0x30;
constexpr size_t kImgOffVa = 0x38;

// ---------------------------------------------------------------------------
// liblitecamdev.so — camera data plane (loaded by ecarx_avm)
// ---------------------------------------------------------------------------
constexpr const char* kLibLiteCamDev = "liblitecamdev.so";
constexpr const char* kSymFrameGetImgBuffer =
        "_ZN3Mtk15LiteCameraFrame12getImgBufferEv";
constexpr const char* kSymFrameGetGraphicBuffer =
        "_ZN3Mtk15LiteCameraFrame16getGraphicBufferEv";
constexpr const char* kSymFrameVtable = "_ZTVN3Mtk15LiteCameraFrameE";
constexpr int kVtableSlotGetImgBuffer = 9;  // (0x2f7c8 - 0x2f780) / 8
constexpr const char* kSymMgrOpenCamera = "_ZN3Mtk13LiteCameraMgr10openCameraEi";
constexpr const char* kSymMgrGetCameraList =
        "_ZN3Mtk13LiteCameraMgr13getCameraListEv";
constexpr const char* kSymDeviceGetCamInfo =
        "_ZN3Mtk16LiteCameraDevice11get_caminfoEPiS1_S1_";
constexpr const char* kSymDeviceStart = "_ZN3Mtk16LiteCameraDevice5startEv";
constexpr const char* kSymDeviceStop = "_ZN3Mtk16LiteCameraDevice4stopEv";
constexpr const char* kSymDeviceDump = "_ZN3Mtk16LiteCameraDevice4dumpEPhmPc";
constexpr const char* kSymDeviceHwConvertRvc =
        "_ZN3Mtk16LiteCameraDevice20hw_convert_image_rvcEiiimiiimii";
constexpr const char* kSymDeviceShowCamFrame =
        "_ZN3Mtk16LiteCameraDevice14show_cam_frameElb";

// ---------------------------------------------------------------------------
// libAvmStateManger.so — gear / reverse / turn-light state machine
// (loaded by ecarx_avm; receives MMI + vehicle commands)
// ---------------------------------------------------------------------------
constexpr const char* kLibAvmStateManger = "libAvmStateManger.so";
constexpr const char* kSymStateRecvVehicleCmd =
        "_ZN14AvmStateManger14recvVehicleCmdEiPhj";
constexpr const char* kSymStateOnGear =
        "_ZN14AvmStateManger18onVehicleEventGearEPhh";
constexpr const char* kSymStateOnTurnLight =
        "_ZN14AvmStateManger23onVehicleEventTurnLightEPhh";
constexpr const char* kSymStateOnAcc =
        "_ZN14AvmStateManger17onVehicleEventAccEPhh";
constexpr const char* kSymStateOnSpeed =
        "_ZN14AvmStateManger22onVehicleEventIpkSpeedEPhh";
constexpr const char* kSymStateOnRadar =
        "_ZN14AvmStateManger19onVehicleEventRadarEPhh";
constexpr const char* kSymStateOnSteeringRod =
        "_ZN14AvmStateManger26onVehicleEventSTEERING_RODEPhh";
constexpr const char* kSymStateIsReverse =
        "_ZN14AvmStateManger15isInGearReverseEv";
constexpr const char* kSymStateGetGearInfo =
        "_ZN14AvmStateManger11getGearInfoEv";
constexpr const char* kSymStateProcessGear =
        "_ZN14AvmStateManger17processGearSignalEv";
constexpr const char* kSymStateRecvMmiCmd =
        "_ZN14AvmStateManger10recvMmiCmdE8MmiCmdIdh";
constexpr const char* kSymStateNotifyMmi =
        "_ZN14AvmStateManger18notifyAvmState2MmiE8AvmCmdIdhjj";
constexpr const char* kSymStateRegisterCallback =
        "_ZN14AvmStateManger16registerCallbackEP15IAvmStateManger";
// Vtable base for the singleton state machine. Absent on some builds; the hook
// degrades to the frame plane only.
constexpr const char* kSymStateVtable = "_ZTV14AvmStateManger";

// ---------------------------------------------------------------------------
// libAvmAdapter.so / libAvmUtil.so — reverse-display control plane
// (loaded by /system/bin/ecarx_reverse_display = ECarxAvmService host)
// ---------------------------------------------------------------------------
constexpr const char* kLibAvmAdapter = "libAvmAdapter.so";
constexpr const char* kLibAvmUtil = "libAvmUtil.so";
constexpr const char* kSymVehicleHalGetGear =
        "_ZN11vehicle_hal15getGearPositionEv";
constexpr const char* kSymVehicleHalGetSpeed =
        "_ZN11vehicle_hal15getVehicleSpeedEv";
constexpr const char* kSymVehicleHalGetAcc =
        "_ZN11vehicle_hal11getAccStateEv";
constexpr const char* kSymEcarxGetGear =
        "_ZN12ecarx_carlib23EcarxVehicleDataManager15getGearPositionEv";
constexpr const char* kSymEcarxGetRvcDefaultGear =
        "_ZN12ecarx_carlib23EcarxVehicleDataManager18getRVCDefaultRGearEv";
constexpr const char* kSymEcarxSetCameraPower =
        "_ZN12ecarx_carlib23EcarxVehicleDataManager14setCameraPowerEb";
constexpr const char* kSymEcarxSetRvcStatus =
        "_ZN12ecarx_carlib23EcarxVehicleDataManager18setRvcCameraStatusE15RvcSendFuncInfo16RvcSendFuncState";
constexpr const char* kSymEcarxSetMmiRvcState =
        "_ZN12ecarx_carlib23EcarxVehicleDataManager14setMMIRVCStateEb";
constexpr const char* kSymExternalHighRvcInit =
        "_ZN15ExternalHighRvc11camera_initEiiiii";
constexpr const char* kSymExternalHighRvcStatus =
        "_ZN15ExternalHighRvc13camera_statusEv";
constexpr const char* kSymExternalHighRvcUninit =
        "_ZN15ExternalHighRvc13camera_uninitEv";
constexpr const char* kSymExternalHighAvmReverseMsg =
        "_ZN15ExternalHighAvm16send_reverse_msgEh";
constexpr const char* kSymRvcCheckStart =
        "_ZN12ecarx_daemon9rvc_check19StartRvcStatusCheckEv";
constexpr const char* kSymRvcCheckIsLock =
        "_ZN12ecarx_daemon9rvc_check18isCameraSignalLockEv";
constexpr const char* kSymLcdBacklightReverse =
        "_ZN12ecarx_daemon20AVMLCDDisplayControl28EnableLCDBackLightForReverseEi";

// Vendor control-socket commands (strings in ecarx_message_queue.cpp).
constexpr const char* kCmdStopBoot = "COMMAND_STOP_BOOT";
constexpr const char* kCmdEnterAvm = "COMMAND_ENTER_AVM";
constexpr const char* kCmdExitAvm = "COMMAND_EXIT_AVM";
constexpr const char* kCmdEnterAvmSk = "COMMAND_ENTER_AVM_SK";
constexpr const char* kCmdExitAvmSk = "COMMAND_EXIT_AVM_SK";

// ---------------------------------------------------------------------------
// Runtime signals / logs / properties
// ---------------------------------------------------------------------------
constexpr const char* kTagAvmState = "ecarx_avm_state";
constexpr const char* kTagAvmSocket = "ecarx_avm_SocketCommand";
constexpr const char* kTagLiteCamera = "LiteCameraFrame";
constexpr const char* kTagAvmHook = "AvmHook";

constexpr const char* kSigGear = "Vehicle_Gear";
constexpr const char* kSigAcc = "Vehicle_Acc";
constexpr const char* kSigTurnLight = "Vehicle_TurnLight";
constexpr const char* kSigSpeed = "Vehicle_IPK_Speed";
constexpr const char* kSigSteeringRod = "Vehicle_STEERING_ROD";
constexpr const char* kSigRadar = "Vehicle_Radar";

// Observed on the test car (P). R / N / D values are captured with the live
// reverse test; keep this in sync with the AVM logs.
constexpr uint8_t kGearPark = 0x05;
constexpr uint32_t kGearUnknown = 0xffffffff;

// Vehicle_TurnLight values seen in the AVM state log. The hook publishes the
// raw byte so the App can decide; these constants only document the mapping.
constexpr uint32_t kIndicatorNone = 0x00;
constexpr uint32_t kIndicatorLeft = 0x01;
constexpr uint32_t kIndicatorRight = 0x02;
constexpr uint32_t kIndicatorHazard = 0x03;

constexpr const char* kPropCameraOpenState = "ecarx.camera.openstate";
constexpr const char* kPropAvmDisplay = "ecarx.avm.display";
constexpr const char* kPropVideoRequestAvm = "VIDEO_REQUEST_AVM";

// App-side detection packages (AvmForegroundMonitor). The 23-model uses a
// native reverse-display surface instead of an Activity, so top-activity
// detection alone is not reliable on this unit.
constexpr const char* kPkgCameraService = "com.ecarx.cameraservice";
constexpr const char* kPkgPdc = "ecarx.pdc";
constexpr const char* kPkgAvmLogin = "com.neusoft.avmlogin";
constexpr const char* kPkgDvrLogin = "com.neusoft.dvrlogin";
constexpr const char* kPkgCamera360 = "ecarx.camera.calibration";

}  // namespace evcam_avm
