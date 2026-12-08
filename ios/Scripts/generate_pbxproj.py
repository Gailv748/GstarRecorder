#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成 GstarRecorder.xcodeproj/project.pbxproj。
使用确定性的对象 ID，避免手写 pbxproj 时的 UUID 交叉引用错误。
用法：python3 Scripts/generate_pbxproj.py
"""
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "GstarRecorder.xcodeproj" / "project.pbxproj"

# 源文件（按编译顺序无关，Xcode 并行编译）
SOURCES = [
    "GstarRecorderApp.swift",
    "ContentView.swift",
    "Models.swift",
    "HTTPClient.swift",
    "LivePlatforms.swift",
    "Recorder.swift",
    "StreamDownloader.swift",
    "FLVRemuxer.swift",
    "TSRemuxer.swift",
    "MP4Muxer.swift",
    "FileManager+Ext.swift",
]
# 非编译但需出现在工程里的文件（info.plist / entitlements 通过 build setting 引用，这里仅作展示引用）
OTHER_FILES = ["Info.plist", "GstarRecorder.entitlements"]

_counter = [0]


def oid():
    """返回一个 24 位十六进制、确定性的对象 ID。"""
    _counter[0] += 1
    return "A1B2C3D4%016X" % _counter[0]


# 预先分配 ID
ID = {
    "project": oid(),
    "mainGroup": oid(),
    "productsGroup": oid(),
    "srcGroup": oid(),
    "appTarget": oid(),
    "sourcesPhase": oid(),
    "frameworksPhase": oid(),
    "resourcesPhase": oid(),
    "projectConfList": oid(),
    "targetConfList": oid(),
    "projectDebug": oid(),
    "projectRelease": oid(),
    "targetDebug": oid(),
    "targetRelease": oid(),
    "productApp": oid(),
}
for f in SOURCES:
    ID["ref:" + f] = oid()
    ID["build:" + f] = oid()
for f in OTHER_FILES:
    ID["ref:" + f] = oid()


def q(s):
    return s  # 值已在模板中用合适形式书写


L = []
a = L.append

a("// !$*UTF8*$!")
a("{")
a("\tarchiveVersion = 1;")
a("\tclasses = {")
a("\t};")
a("\tobjectVersion = 56;")
a("\tobjects = {")

# ---- PBXBuildFile ----
a("")
a("/* Begin PBXBuildFile section */")
for f in SOURCES:
    a("\t\t%s /* %s in Sources */ = {isa = PBXBuildFile; fileRef = %s /* %s */; };" %
      (ID["build:" + f], f, ID["ref:" + f], f))
a("/* End PBXBuildFile section */")

# ---- PBXFileReference ----
a("")
a("/* Begin PBXFileReference section */")
a("\t\t%s /* GstarRecorder.app */ = {isa = PBXFileReference; explicitFileType = wrapper.application; includeInIndex = 0; path = GstarRecorder.app; sourceTree = BUILT_PRODUCTS_DIR; };" % ID["productApp"])
for f in SOURCES:
    a("\t\t%s /* %s */ = {isa = PBXFileReference; lastKnownFileType = sourcecode.swift; path = %s; sourceTree = \"<group>\"; };" %
      (ID["ref:" + f], f, f))
for f in OTHER_FILES:
    ftype = "text.plist.xml" if f.endswith(".plist") else "text.plist.entitlements"
    a("\t\t%s /* %s */ = {isa = PBXFileReference; lastKnownFileType = %s; path = %s; sourceTree = \"<group>\"; };" %
      (ID["ref:" + f], f, ftype, f))
a("/* End PBXFileReference section */")

# ---- PBXFrameworksBuildPhase ----
a("")
a("/* Begin PBXFrameworksBuildPhase section */")
a("\t\t%s /* Frameworks */ = {" % ID["frameworksPhase"])
a("\t\t\tisa = PBXFrameworksBuildPhase;")
a("\t\t\tbuildActionMask = 2147483647;")
a("\t\t\tfiles = (")
a("\t\t\t);")
a("\t\t\trunOnlyForDeploymentPostprocessing = 0;")
a("\t\t};")
a("/* End PBXFrameworksBuildPhase section */")

# ---- PBXGroup ----
a("")
a("/* Begin PBXGroup section */")
a("\t\t%s = {" % ID["mainGroup"])
a("\t\t\tisa = PBXGroup;")
a("\t\t\tchildren = (")
a("\t\t\t\t%s /* GstarRecorder */," % ID["srcGroup"])
a("\t\t\t\t%s /* Products */," % ID["productsGroup"])
a("\t\t\t);")
a("\t\t\tsourceTree = \"<group>\";")
a("\t\t};")
a("\t\t%s /* Products */ = {" % ID["productsGroup"])
a("\t\t\tisa = PBXGroup;")
a("\t\t\tchildren = (")
a("\t\t\t\t%s /* GstarRecorder.app */," % ID["productApp"])
a("\t\t\t);")
a("\t\t\tname = Products;")
a("\t\t\tsourceTree = \"<group>\";")
a("\t\t};")
a("\t\t%s /* GstarRecorder */ = {" % ID["srcGroup"])
a("\t\t\tisa = PBXGroup;")
a("\t\t\tchildren = (")
for f in SOURCES + OTHER_FILES:
    a("\t\t\t\t%s /* %s */," % (ID["ref:" + f], f))
a("\t\t\t);")
a("\t\t\tpath = GstarRecorder;")
a("\t\t\tsourceTree = \"<group>\";")
a("\t\t};")
a("/* End PBXGroup section */")

# ---- PBXNativeTarget ----
a("")
a("/* Begin PBXNativeTarget section */")
a("\t\t%s /* GstarRecorder */ = {" % ID["appTarget"])
a("\t\t\tisa = PBXNativeTarget;")
a("\t\t\tbuildConfigurationList = %s /* Build configuration list for PBXNativeTarget \"GstarRecorder\" */;" % ID["targetConfList"])
a("\t\t\tbuildPhases = (")
a("\t\t\t\t%s /* Sources */," % ID["sourcesPhase"])
a("\t\t\t\t%s /* Frameworks */," % ID["frameworksPhase"])
a("\t\t\t\t%s /* Resources */," % ID["resourcesPhase"])
a("\t\t\t);")
a("\t\t\tbuildRules = (")
a("\t\t\t);")
a("\t\t\tdependencies = (")
a("\t\t\t);")
a("\t\t\tname = GstarRecorder;")
a("\t\t\tproductName = GstarRecorder;")
a("\t\t\tproductReference = %s /* GstarRecorder.app */;" % ID["productApp"])
a("\t\t\tproductType = \"com.apple.product-type.application\";")
a("\t\t};")
a("/* End PBXNativeTarget section */")

# ---- PBXProject ----
a("")
a("/* Begin PBXProject section */")
a("\t\t%s /* Project object */ = {" % ID["project"])
a("\t\t\tisa = PBXProject;")
a("\t\t\tattributes = {")
a("\t\t\t\tBuildIndependentTargetsInParallel = 1;")
a("\t\t\t\tLastUpgradeCheck = 1500;")
a("\t\t\t\tTargetAttributes = {")
a("\t\t\t\t\t%s = {" % ID["appTarget"])
a("\t\t\t\t\t\tCreatedOnToolsVersion = 15.0;")
a("\t\t\t\t\t};")
a("\t\t\t\t};")
a("\t\t\t};")
a("\t\t\tbuildConfigurationList = %s /* Build configuration list for PBXProject \"GstarRecorder\" */;" % ID["projectConfList"])
a("\t\t\tcompatibilityVersion = \"Xcode 14.0\";")
a("\t\t\tdevelopmentRegion = en;")
a("\t\t\thasScannedForEncodings = 0;")
a("\t\t\tknownRegions = (")
a("\t\t\t\ten,")
a("\t\t\t\tBase,")
a("\t\t\t);")
a("\t\t\tmainGroup = %s;" % ID["mainGroup"])
a("\t\t\tproductRefGroup = %s /* Products */;" % ID["productsGroup"])
a("\t\t\tprojectDirPath = \"\";")
a("\t\t\tprojectRoot = \"\";")
a("\t\t\ttargets = (")
a("\t\t\t\t%s /* GstarRecorder */," % ID["appTarget"])
a("\t\t\t);")
a("\t\t};")
a("/* End PBXProject section */")

# ---- PBXResourcesBuildPhase ----
a("")
a("/* Begin PBXResourcesBuildPhase section */")
a("\t\t%s /* Resources */ = {" % ID["resourcesPhase"])
a("\t\t\tisa = PBXResourcesBuildPhase;")
a("\t\t\tbuildActionMask = 2147483647;")
a("\t\t\tfiles = (")
a("\t\t\t);")
a("\t\t\trunOnlyForDeploymentPostprocessing = 0;")
a("\t\t};")
a("/* End PBXResourcesBuildPhase section */")

# ---- PBXSourcesBuildPhase ----
a("")
a("/* Begin PBXSourcesBuildPhase section */")
a("\t\t%s /* Sources */ = {" % ID["sourcesPhase"])
a("\t\t\tisa = PBXSourcesBuildPhase;")
a("\t\t\tbuildActionMask = 2147483647;")
a("\t\t\tfiles = (")
for f in SOURCES:
    a("\t\t\t\t%s /* %s in Sources */," % (ID["build:" + f], f))
a("\t\t\t);")
a("\t\t\trunOnlyForDeploymentPostprocessing = 0;")
a("\t\t};")
a("/* End PBXSourcesBuildPhase section */")

# ---- XCBuildConfiguration (project) ----
a("")
a("/* Begin XCBuildConfiguration section */")
a("\t\t%s /* Debug */ = {" % ID["projectDebug"])
a("\t\t\tisa = XCBuildConfiguration;")
a("\t\t\tbuildSettings = {")
a("\t\t\t\tALWAYS_SEARCH_USER_PATHS = NO;")
a("\t\t\t\tCLANG_ANALYZER_NONNULL = YES;")
a("\t\t\t\tCLANG_ENABLE_MODULES = YES;")
a("\t\t\t\tCLANG_ENABLE_OBJC_ARC = YES;")
a("\t\t\t\tCOPY_PHASE_STRIP = NO;")
a("\t\t\t\tDEBUG_INFORMATION_FORMAT = dwarf;")
a("\t\t\t\tENABLE_STRICT_OBJC_MSGSEND = YES;")
a("\t\t\t\tENABLE_TESTABILITY = YES;")
a("\t\t\t\tGCC_C_LANGUAGE_STANDARD = gnu17;")
a("\t\t\t\tGCC_DYNAMIC_NO_PIC = NO;")
a("\t\t\t\tGCC_NO_COMMON_BLOCKS = YES;")
a("\t\t\t\tGCC_OPTIMIZATION_LEVEL = 0;")
a("\t\t\t\tGCC_PREPROCESSOR_DEFINITIONS = (")
a("\t\t\t\t\t\"DEBUG=1\",")
a("\t\t\t\t\t\"$(inherited)\",")
a("\t\t\t\t);")
a("\t\t\t\tIPHONEOS_DEPLOYMENT_TARGET = 15.0;")
a("\t\t\t\tMTL_ENABLE_DEBUG_INFO = INCLUDE_SOURCE;")
a("\t\t\t\tMTL_FAST_MATH = YES;")
a("\t\t\t\tONLY_ACTIVE_ARCH = YES;")
a("\t\t\t\tSDKROOT = iphoneos;")
a("\t\t\t\tSWIFT_ACTIVE_COMPILATION_CONDITIONS = DEBUG;")
a("\t\t\t\tSWIFT_OPTIMIZATION_LEVEL = \"-Onone\";")
a("\t\t\t};")
a("\t\t\tname = Debug;")
a("\t\t};")
a("\t\t%s /* Release */ = {" % ID["projectRelease"])
a("\t\t\tisa = XCBuildConfiguration;")
a("\t\t\tbuildSettings = {")
a("\t\t\t\tALWAYS_SEARCH_USER_PATHS = NO;")
a("\t\t\t\tCLANG_ANALYZER_NONNULL = YES;")
a("\t\t\t\tCLANG_ENABLE_MODULES = YES;")
a("\t\t\t\tCLANG_ENABLE_OBJC_ARC = YES;")
a("\t\t\t\tCOPY_PHASE_STRIP = NO;")
a("\t\t\t\tDEBUG_INFORMATION_FORMAT = \"dwarf-with-dsym\";")
a("\t\t\t\tENABLE_NS_ASSERTIONS = NO;")
a("\t\t\t\tENABLE_STRICT_OBJC_MSGSEND = YES;")
a("\t\t\t\tGCC_C_LANGUAGE_STANDARD = gnu17;")
a("\t\t\t\tGCC_NO_COMMON_BLOCKS = YES;")
a("\t\t\t\tIPHONEOS_DEPLOYMENT_TARGET = 15.0;")
a("\t\t\t\tMTL_ENABLE_DEBUG_INFO = NO;")
a("\t\t\t\tMTL_FAST_MATH = YES;")
a("\t\t\t\tSDKROOT = iphoneos;")
a("\t\t\t\tSWIFT_COMPILATION_MODE = wholemodule;")
a("\t\t\t\tSWIFT_OPTIMIZATION_LEVEL = \"-O\";")
a("\t\t\t\tVALIDATE_PRODUCT = YES;")
a("\t\t\t};")
a("\t\t\tname = Release;")
a("\t\t};")

common_target = [
    ("\t\t\t\tASSETCATALOG_COMPILER_APPICON_NAME = AppIcon;",),
    ("\t\t\t\tCODE_SIGN_ENTITLEMENTS = GstarRecorder/GstarRecorder.entitlements;",),
    ("\t\t\t\tCODE_SIGN_STYLE = Manual;",),
    ("\t\t\t\tCURRENT_PROJECT_VERSION = 1;",),
    ("\t\t\t\tDEVELOPMENT_TEAM = TEAMID;",),
    ("\t\t\t\tENABLE_PREVIEWS = YES;",),
    ("\t\t\t\tGENERATE_INFOPLIST_FILE = YES;",),
    ("\t\t\t\tINFOPLIST_FILE = GstarRecorder/Info.plist;",),
    ('\t\t\t\tINFOPLIST_KEY_UIApplicationSceneManifest_Generation = YES;',),
    ('\t\t\t\tIPHONEOS_DEPLOYMENT_TARGET = 15.0;',),
    ("\t\t\t\tLD_RUNPATH_SEARCH_PATHS = (",),
    ("\t\t\t\t\t\"$(inherited)\",",),
    ("\t\t\t\t\t\"@executable_path/Frameworks\",",),
    ("\t\t\t\t);",),
    ("\t\t\t\tMARKETING_VERSION = 1.0.0;",),
    ("\t\t\t\tPRODUCT_BUNDLE_IDENTIFIER = com.gstar.recorder.ios;",),
    ("\t\t\t\tPRODUCT_NAME = \"$(TARGET_NAME)\";",),
    ("\t\t\t\tSWIFT_EMIT_LOC_STRINGS = YES;",),
    ("\t\t\t\tSWIFT_VERSION = 5.0;",),
    ("\t\t\t\tTARGETED_DEVICE_FAMILY = \"1,2\";",),
]
a("\t\t%s /* Debug */ = {" % ID["targetDebug"])
a("\t\t\tisa = XCBuildConfiguration;")
a("\t\t\tbuildSettings = {")
for (line,) in common_target:
    a(line)
a("\t\t\t};")
a("\t\t\tname = Debug;")
a("\t\t};")
a("\t\t%s /* Release */ = {" % ID["targetRelease"])
a("\t\t\tisa = XCBuildConfiguration;")
a("\t\t\tbuildSettings = {")
for (line,) in common_target:
    a(line)
a("\t\t\t};")
a("\t\t\tname = Release;")
a("\t\t};")
a("/* End XCBuildConfiguration section */")

# ---- XCConfigurationList ----
a("")
a("/* Begin XCConfigurationList section */")
a("\t\t%s /* Build configuration list for PBXProject \"GstarRecorder\" */ = {" % ID["projectConfList"])
a("\t\t\tisa = XCConfigurationList;")
a("\t\t\tbuildConfigurations = (")
a("\t\t\t\t%s /* Debug */," % ID["projectDebug"])
a("\t\t\t\t%s /* Release */," % ID["projectRelease"])
a("\t\t\t);")
a("\t\t\tdefaultConfigurationIsVisible = 0;")
a("\t\t\tdefaultConfigurationName = Release;")
a("\t\t};")
a("\t\t%s /* Build configuration list for PBXNativeTarget \"GstarRecorder\" */ = {" % ID["targetConfList"])
a("\t\t\tisa = XCConfigurationList;")
a("\t\t\tbuildConfigurations = (")
a("\t\t\t\t%s /* Debug */," % ID["targetDebug"])
a("\t\t\t\t%s /* Release */," % ID["targetRelease"])
a("\t\t\t);")
a("\t\t\tdefaultConfigurationIsVisible = 0;")
a("\t\t\tdefaultConfigurationName = Release;")
a("\t\t};")
a("/* End XCConfigurationList section */")

a("\t};")
a("\trootObject = %s /* Project object */;" % ID["project"])
a("}")

OUT.parent.mkdir(parents=True, exist_ok=True)
OUT.write_text("\n".join(L) + "\n", encoding="utf-8")
print("已生成:", OUT)
print("对象数:", len(ID))
