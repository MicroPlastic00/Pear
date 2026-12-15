// SPDX-License-Identifier: GPL-3.0-or-later
// Pear Assistant's hands in iOS. Pear hears a spoken request on Android
// (app/src/dev/idroid/panel/PearAssistant.java) and sends it here over two FIFOs it makes in the
// root before iOS starts (AssistantLink.java): requests come in on /private/var/pear-assist-in,
// answers go out on /private/var/pear-assist-out. They live in Pear's private directory on
// Android and are root's alone in iOS. Only fixed requests are accepted, a line each:
//
//   <id> OPEN <bundle id>   open an installed app            <id> OK <how> | <id> ERR <why>
//   <id> TIMER <seconds>    start a timer in the Clock        <id> OK started|shown | <id> ERR <why>
//   <id> APPS               the apps on the Home Screen       <id> APP <bundle id>\t<name> ... <id> OK <n>
//   <id> PROBE              the timer API this firmware has   (written to /private/var/pear-assistantd.log)
//   <id> VOICES             iOS's speech voices                <id> VOICE <id>\t<name>\t<lang>\t<quality> ... <id> OK <n>
//   <id> SAY <voice> <text> the text spoken into a WAV file    <id> OK <path> <voice id> | <id> ERR <why>
//                           (voice: "siri" for a Siri voice, a voice identifier or a language)
//   <id> SOUNDS             Siri's sounds as WAV files          <id> SOUND <name> <path> ... <id> OK <n>
//   <id> MSG <target> <selector> [arg...]   an Objective-C message, for finding iOS's own APIs
//   <id> CLASSES <prefix> | METHODS <class> | LOAD <path>       the same: what there is to call
//
// Speech and sounds are files under /private/var/pear-siri that Pear plays on Android: the
// voices and sounds are this iOS's own, used where they are, never copied out of the firmware.
//
// Timers are the Clock's own (MobileTimer's MTTimerManager, served by mobiletimerd), so they
// show in the Clock app and ring as its timers do. Siri is not used.
#import <AVFoundation/AVFoundation.h>
#import <Foundation/Foundation.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <objc/message.h>
#include <objc/runtime.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static const char *kIn = "/private/var/pear-assist-in", *kOut = "/private/var/pear-assist-out";
static const char *kLog = "/private/var/pear-assistantd.log";
static int answers = -1;

@interface LSApplicationWorkspace : NSObject
+ (instancetype)defaultWorkspace;
- (BOOL)openApplicationWithBundleID:(NSString *)identifier;
- (NSArray *)allInstalledApplications;
@end

// MobileTimer's timer API, looked up at run time (respondsToSelector: first). Declared so that
// ARC knows what an init returns and consumes; called through objc_msgSend it would not.
@interface NSObject (PearAssistantTimer)
- (instancetype)initWithState:(NSUInteger)state duration:(double)duration;
- (void)setDuration:(double)duration;
- (void)setState:(NSUInteger)state;
- (id)addTimer:(id)timer;
- (id)resultWithTimeout:(double)timeout error:(NSError **)error;
@end

static void logLine(NSString *line) {
  int fd = open(kLog, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
  if (fd < 0) return;
  NSString *stamped = [NSString stringWithFormat:@"%@ %@\n", [NSDate date], line];
  NSData *d = [stamped dataUsingEncoding:NSUTF8StringEncoding];
  write(fd, d.bytes, d.length);
  close(fd);
}

static void answer(NSString *id_, NSString *rest) {
  NSString *line = [NSString stringWithFormat:@"%@ %@\n", id_, rest];
  NSData *d = [line dataUsingEncoding:NSUTF8StringEncoding];
  const uint8_t *p = d.bytes;
  size_t left = d.length;
  while (left > 0) {
    ssize_t n = write(answers, p, left);
    if (n < 0) {
      if (errno == EINTR) continue;
      return;
    }
    p += n;
    left -= (size_t)n;
  }
}

static id call(id target, NSString *name) {
  SEL s = NSSelectorFromString(name);
  return [target respondsToSelector:s] ? ((id (*)(id, SEL))objc_msgSend)(target, s) : nil;
}

static void framework(NSString *path) {
  dlopen(path.fileSystemRepresentation, RTLD_NOW);
}

// ---- Apps ---------------------------------------------------------------------------------

static NSString *clean(NSString *s) {
  return [[s componentsSeparatedByCharactersInSet:NSCharacterSet.controlCharacterSet] componentsJoinedByString:@" "];
}

static void listApps(NSString *id_) {
  framework(@"/System/Library/Frameworks/CoreServices.framework/CoreServices");
  LSApplicationWorkspace *ws = [NSClassFromString(@"LSApplicationWorkspace") defaultWorkspace];
  NSArray *apps = [ws respondsToSelector:@selector(allInstalledApplications)] ? [ws allInstalledApplications] : nil;
  if (!apps) {
    answer(id_, @"ERR no app list");
    return;
  }
  NSUInteger count = 0;
  for (id app in apps) @autoreleasepool {
    NSString *bundle = call(app, @"bundleIdentifier") ?: call(app, @"applicationIdentifier");
    NSString *name = call(app, @"localizedName");
    NSArray *tags = call(app, @"appTags");
    if (![bundle isKindOfClass:NSString.class] || ![name isKindOfClass:NSString.class] || name.length == 0) continue;
    if ([tags isKindOfClass:NSArray.class] && [tags containsObject:@"hidden"]) continue;
    answer(id_, [NSString stringWithFormat:@"APP %@\t%@", clean(bundle), clean(name)]);
    count++;
  }
  answer(id_, [NSString stringWithFormat:@"OK %lu", (unsigned long)count]);
}

static BOOL validBundle(NSString *b) {
  if (b.length == 0 || b.length > 255) return NO;
  NSCharacterSet *bad = [[NSCharacterSet characterSetWithCharactersInString:
      @"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.-_"] invertedSet];
  return [b rangeOfCharacterFromSet:bad].location == NSNotFound;
}

// Opens an app as the Home Screen does: LaunchServices (as idroid-installd opens the clipboard
// app), else FrontBoard's open-application service, else SpringBoardServices.
static NSString *openApp(NSString *bundle) {
  if (!validBundle(bundle)) return @"ERR bad bundle id";
  framework(@"/System/Library/Frameworks/CoreServices.framework/CoreServices");
  Class proxyClass = NSClassFromString(@"LSApplicationProxy");
  SEL forId = NSSelectorFromString(@"applicationProxyForIdentifier:");
  if ([proxyClass respondsToSelector:forId]) {
    id proxy = ((id (*)(id, SEL, id))objc_msgSend)(proxyClass, forId, bundle);
    SEL installed = NSSelectorFromString(@"isInstalled");
    if (proxy && [proxy respondsToSelector:installed] && !((BOOL (*)(id, SEL))objc_msgSend)(proxy, installed))
      return @"ERR not installed";
  }
  LSApplicationWorkspace *ws = [NSClassFromString(@"LSApplicationWorkspace") defaultWorkspace];
  if ([ws respondsToSelector:@selector(openApplicationWithBundleID:)] && [ws openApplicationWithBundleID:bundle])
    return @"OK ls";

  framework(@"/System/Library/PrivateFrameworks/FrontBoardServices.framework/FrontBoardServices");
  Class service = NSClassFromString(@"FBSOpenApplicationService");
  id fbs = call(service, @"serviceWithDefaultShellEndpoint") ?: [service new];
  SEL open = NSSelectorFromString(@"openApplication:withOptions:completion:");
  if ([fbs respondsToSelector:open]) {
    __block NSError *failure = nil;
    __block BOOL finished = NO;
    dispatch_semaphore_t done = dispatch_semaphore_create(0);
    void (^completion)(id, NSError *) = ^(id process, NSError *error) {
      failure = error;
      finished = YES;
      dispatch_semaphore_signal(done);
    };
    ((void (*)(id, SEL, id, id, id))objc_msgSend)(fbs, open, bundle, nil, completion);
    dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 4 * NSEC_PER_SEC));
    if (finished && !failure) return @"OK fbs";
    if (failure) logLine([NSString stringWithFormat:@"FBS open %@: %@", bundle, failure]);
  }

  void *sbs = dlopen("/System/Library/PrivateFrameworks/SpringBoardServices.framework/SpringBoardServices", RTLD_NOW);
  int (*launch)(CFStringRef, Boolean) = sbs ? (int (*)(CFStringRef, Boolean))dlsym(sbs, "SBSLaunchApplicationWithIdentifier") : NULL;
  if (launch) {
    int status = launch((__bridge CFStringRef)bundle, false);
    if (status == 0) return @"OK sbs";
    logLine([NSString stringWithFormat:@"SBS open %@: %d", bundle, status]);
  }
  return @"ERR not opened";
}

// ---- Timers -------------------------------------------------------------------------------

static void dumpClass(NSMutableString *out, NSString *name) {
  Class c = NSClassFromString(name);
  if (!c) {
    [out appendFormat:@"%@: missing\n", name];
    return;
  }
  for (Class k = c; k && k != NSObject.class; k = class_getSuperclass(k)) {
    [out appendFormat:@"%@ : %@\n", NSStringFromClass(k), NSStringFromClass(class_getSuperclass(k))];
    for (int meta = 0; meta < 2; meta++) {
      unsigned n = 0;
      Method *m = class_copyMethodList(meta ? object_getClass(k) : k, &n);
      for (unsigned i = 0; i < n; i++)
        [out appendFormat:@"  %c%s %s\n", meta ? '+' : '-', sel_getName(method_getName(m[i])),
                          method_getTypeEncoding(m[i]) ?: ""];
      free(m);
    }
  }
}

static void probe(void) {
  framework(@"/System/Library/PrivateFrameworks/MobileTimer.framework/MobileTimer");
  NSMutableString *out = [NSMutableString stringWithString:@"PROBE\n"];
  for (NSString *name in @[@"MTTimerManager", @"MTMutableTimer", @"MTTimer", @"NAFuture"]) dumpClass(out, name);
  logLine(out);
}

static id waitFuture(id future, NSError **error) {
  if ([future respondsToSelector:@selector(resultWithTimeout:error:)])
    return [(NSObject *)future resultWithTimeout:5.0 error:error];
  return future;
}

// A running timer of the length asked for, added to the Clock's (MTTimerState 3 = running).
static NSString *clockTimer(double seconds) {
  framework(@"/System/Library/PrivateFrameworks/MobileTimer.framework/MobileTimer");
  Class managerClass = NSClassFromString(@"MTTimerManager"), timerClass = NSClassFromString(@"MTMutableTimer");
  if (!managerClass || !timerClass) return @"no MobileTimer";
  static id manager;
  if (!manager) manager = [[managerClass alloc] init];
  id timer = nil;
  if ([timerClass instancesRespondToSelector:@selector(initWithState:duration:)]) {
    timer = [(NSObject *)[timerClass alloc] initWithState:3 duration:seconds];
  } else {
    timer = [[timerClass alloc] init];
    if (![timer respondsToSelector:@selector(setDuration:)]) return @"no setDuration:";
    [(NSObject *)timer setDuration:seconds];
    if ([timer respondsToSelector:@selector(setState:)]) [(NSObject *)timer setState:3];
  }
  if (!timer) return @"no timer";
  if (![manager respondsToSelector:@selector(addTimer:)]) return @"no addTimer:";
  NSError *error = nil;
  id future = [(NSObject *)manager addTimer:timer];
  id added = waitFuture(future, &error);
  if (error) return [NSString stringWithFormat:@"addTimer: %@", error.localizedDescription];
  logLine([NSString stringWithFormat:@"timer %.0f s added: %@", seconds, added]);
  return nil;
}

static NSString *startTimer(NSString *arg) {
  double seconds = arg.doubleValue;
  if (seconds < 1 || seconds > 24 * 3600) return @"ERR bad length";
  NSString *failed = nil;
  @try {
    failed = clockTimer(seconds);
  } @catch (NSException *e) {
    failed = [NSString stringWithFormat:@"%@: %@", e.name, e.reason];
  }
  if (!failed) return @"OK started";
  logLine([@"timer: " stringByAppendingString:failed]);
  probe();
  // Not started: the Clock, where the user can start it.
  NSString *opened = openApp(@"com.apple.mobiletimer");
  return [opened hasPrefix:@"OK"] ? @"OK shown" : [@"ERR " stringByAppendingString:failed];
}

// ---- Speech and sounds (Siri mode) ---------------------------------------------------------

static NSString *const kSiriDir = @"/private/var/pear-siri";
static AVSpeechSynthesizer *synth;  // kept: it renders while the request waits

static void siriDir(void) {
  [[NSFileManager defaultManager] createDirectoryAtPath:kSiriDir withIntermediateDirectories:YES
                                             attributes:@{NSFilePosixPermissions: @0755} error:nil];
}

static NSString *quality(AVSpeechSynthesisVoice *v) {
  switch (v.quality) {
    case AVSpeechSynthesisVoiceQualityEnhanced: return @"enhanced";
    case AVSpeechSynthesisVoiceQualityPremium: return @"premium";
    default: return @"default";
  }
}

static void listVoices(NSString *id_) {
  NSArray<AVSpeechSynthesisVoice *> *voices = [AVSpeechSynthesisVoice speechVoices];
  for (AVSpeechSynthesisVoice *v in voices)
    answer(id_, [NSString stringWithFormat:@"VOICE %@\t%@\t%@\t%@", v.identifier, v.name, v.language, quality(v)]);
  answer(id_, [NSString stringWithFormat:@"OK %lu", (unsigned long)voices.count]);
}

// "siri": an English Siri voice if one is installed (Settings > Accessibility > Spoken Content >
// Voices), the best English voice otherwise. Else an identifier, else a language.
static AVSpeechSynthesisVoice *pickVoice(NSString *want) {
  if ([want isEqualToString:@"siri"]) {
    AVSpeechSynthesisVoice *best = nil;
    NSString *lang = [[NSUserDefaults standardUserDefaults] stringForKey:@"PearSiriLanguage"] ?: @"en-US";
    for (AVSpeechSynthesisVoice *v in [AVSpeechSynthesisVoice speechVoices]) {
      BOOL siri = [v.identifier rangeOfString:@"siri" options:NSCaseInsensitiveSearch].location != NSNotFound;
      if (!siri || ![v.language hasPrefix:@"en"]) continue;
      if (!best || ([v.language isEqualToString:lang] && ![best.language isEqualToString:lang]) ||
          v.quality > best.quality)
        best = v;
    }
    if (best) return best;
    for (AVSpeechSynthesisVoice *v in [AVSpeechSynthesisVoice speechVoices])
      if ([v.language isEqualToString:@"en-US"] && (!best || v.quality > best.quality)) best = v;
    return best;
  }
  if ([want rangeOfString:@"."].location != NSNotFound) return [AVSpeechSynthesisVoice voiceWithIdentifier:want];
  return [AVSpeechSynthesisVoice voiceWithLanguage:want];
}

static void say(NSString *id_, NSString *want, NSString *text) {
  AVSpeechSynthesisVoice *voice = pickVoice(want);
  if (!voice) { answer(id_, @"ERR no voice"); return; }
  if (!synth) synth = [[AVSpeechSynthesizer alloc] init];
  siriDir();
  NSString *path = [NSString stringWithFormat:@"%@/say-%@.wav", kSiriDir, id_];
  [[NSFileManager defaultManager] removeItemAtPath:path error:nil];
  AVSpeechUtterance *u = [AVSpeechUtterance speechUtteranceWithString:text];
  u.voice = voice;
  __block AVAudioFile *file = nil;
  __block BOOL done = NO;
  NSString *vid = voice.identifier;
  [synth writeUtterance:u toBufferCallback:^(AVAudioBuffer *buffer) {
    if (done) return;
    AVAudioPCMBuffer *pcm = [buffer isKindOfClass:[AVAudioPCMBuffer class]] ? (AVAudioPCMBuffer *)buffer : nil;
    NSError *error = nil;
    if (pcm && pcm.frameLength > 0) {
      if (!file) {
        NSDictionary *wav = @{AVFormatIDKey: @(kAudioFormatLinearPCM), AVSampleRateKey: @(pcm.format.sampleRate),
                              AVNumberOfChannelsKey: @(pcm.format.channelCount), AVLinearPCMBitDepthKey: @16,
                              AVLinearPCMIsFloatKey: @NO, AVLinearPCMIsBigEndianKey: @NO};
        file = [[AVAudioFile alloc] initForWriting:[NSURL fileURLWithPath:path] settings:wav
                                      commonFormat:pcm.format.commonFormat interleaved:pcm.format.isInterleaved
                                             error:&error];
      }
      if (file && [file writeFromBuffer:pcm error:&error]) return;
      done = YES;
      file = nil;
      logLine([NSString stringWithFormat:@"say %@: %@", vid, error]);
      dispatch_async(dispatch_get_main_queue(), ^{ answer(id_, [NSString stringWithFormat:@"ERR write: %@", error.localizedDescription]); });
      return;
    }
    // A buffer with no frames: the end.
    done = YES;
    BOOL any = file != nil;
    file = nil;  // closes it
    dispatch_async(dispatch_get_main_queue(), ^{
      answer(id_, any ? [NSString stringWithFormat:@"OK %@ %@", path, vid] : @"ERR nothing spoken");
    });
  }];
}

static NSString *wavOf(NSString *caf, NSString *name) {
  NSError *error = nil;
  AVAudioFile *in = [[AVAudioFile alloc] initForReading:[NSURL fileURLWithPath:caf] error:&error];
  if (!in) return nil;
  AVAudioPCMBuffer *buf = [[AVAudioPCMBuffer alloc] initWithPCMFormat:in.processingFormat
                                                        frameCapacity:(AVAudioFrameCount)in.length];
  if (!buf || ![in readIntoBuffer:buf error:&error]) return nil;
  NSString *path = [NSString stringWithFormat:@"%@/%@.wav", kSiriDir, name];
  NSDictionary *wav = @{AVFormatIDKey: @(kAudioFormatLinearPCM), AVSampleRateKey: @(in.processingFormat.sampleRate),
                        AVNumberOfChannelsKey: @(in.processingFormat.channelCount), AVLinearPCMBitDepthKey: @16,
                        AVLinearPCMIsFloatKey: @NO, AVLinearPCMIsBigEndianKey: @NO};
  AVAudioFile *out = [[AVAudioFile alloc] initForWriting:[NSURL fileURLWithPath:path] settings:wav
                                            commonFormat:in.processingFormat.commonFormat
                                             interleaved:in.processingFormat.isInterleaved error:&error];
  if (!out || ![out writeFromBuffer:buf error:&error]) {
    logLine([NSString stringWithFormat:@"sound %@: %@", name, error]);
    return nil;
  }
  return path;
}

// Siri's own sounds, where this firmware keeps them: the start, done and thinking ones.
static void sounds(NSString *id_) {
  siriDir();
  NSString *dir = @"/System/Library/PrivateFrameworks/AssistantServices.framework";
  NSArray *files = [[NSFileManager defaultManager] contentsOfDirectoryAtPath:dir error:nil];
  int n = 0;
  for (NSString *f in files) {
    if (![f.pathExtension isEqualToString:@"caf"]) continue;
    NSString *name = f.stringByDeletingPathExtension;
    NSString *path = wavOf([dir stringByAppendingPathComponent:f], name);
    if (!path) continue;
    answer(id_, [NSString stringWithFormat:@"SOUND %@ %@", name, path]);
    n++;
  }
  answer(id_, n ? [NSString stringWithFormat:@"OK %d", n] : @"ERR no sounds");
}

// ---- Objective-C probes ---------------------------------------------------------------------

static NSMutableDictionary<NSString *, id> *vars;

static NSString *brief(id o) {
  NSString *d = [o description] ?: @"nil";
  d = [[d componentsSeparatedByCharactersInSet:[NSCharacterSet newlineCharacterSet]] componentsJoinedByString:@" "];
  return d.length > 600 ? [[d substringToIndex:600] stringByAppendingString:@"…"] : d;
}

static id value(NSString *a) {
  if ([a isEqualToString:@"nil"] || a.length < 2) return nil;
  if ([a hasPrefix:@"$"]) return vars[[a substringFromIndex:1]];
  if ([a hasPrefix:@"s:"]) return [[a substringFromIndex:2] stringByRemovingPercentEncoding];
  if ([a hasPrefix:@"c:"]) return NSClassFromString([a substringFromIndex:2]);
  return @([a substringFromIndex:2].doubleValue);  // i:, d:, b:
}

// <target> <selector> [arg...]: target a class or $name; args s:text (percent-encoded), i:, d:,
// b:, c:Class, $name or nil. The result is kept as $_ and $<id>.
static void message(NSString *id_, NSArray<NSString *> *f) {
  if (!vars) vars = [NSMutableDictionary dictionary];
  if (f.count < 4) { answer(id_, @"ERR MSG <target> <selector> [arg...]"); return; }
  id target = [f[2] hasPrefix:@"$"] ? vars[[f[2] substringFromIndex:1]] : NSClassFromString(f[2]);
  SEL sel = NSSelectorFromString(f[3]);
  if (!target) { answer(id_, @"ERR no target"); return; }
  NSMethodSignature *sig = [target methodSignatureForSelector:sel];
  if (!sig) { answer(id_, @"ERR no such method"); return; }
  if (sig.numberOfArguments != f.count - 4 + 2) {
    answer(id_, [NSString stringWithFormat:@"ERR takes %lu arguments", (unsigned long)sig.numberOfArguments - 2]);
    return;
  }
  NSInvocation *inv = [NSInvocation invocationWithMethodSignature:sig];
  inv.target = target;
  inv.selector = sel;
  NSMutableArray *keep = [NSMutableArray array];
  for (NSUInteger i = 4; i < f.count; i++) {
    const char *t = [sig getArgumentTypeAtIndex:i - 2];
    while (*t == 'r' || *t == 'n' || *t == 'N' || *t == 'o' || *t == 'O' || *t == 'R' || *t == 'V') t++;
    id v = value(f[i]);
    if (v) [keep addObject:v];
    switch (*t) {
      case '@': case '#': { __unsafe_unretained id o = v; [inv setArgument:&o atIndex:i - 2]; break; }
      case ':': { SEL s = NSSelectorFromString(v); [inv setArgument:&s atIndex:i - 2]; break; }
      case 'c': case 'B': { BOOL b = [v boolValue]; [inv setArgument:&b atIndex:i - 2]; break; }
      case 'i': case 'I': case 's': case 'S': { int x = [v intValue]; [inv setArgument:&x atIndex:i - 2]; break; }
      case 'l': case 'L': case 'q': case 'Q': { long long x = [v longLongValue]; [inv setArgument:&x atIndex:i - 2]; break; }
      case 'f': { float x = [v floatValue]; [inv setArgument:&x atIndex:i - 2]; break; }
      case 'd': { double x = [v doubleValue]; [inv setArgument:&x atIndex:i - 2]; break; }
      default: answer(id_, [NSString stringWithFormat:@"ERR argument type %s", t]); return;
    }
  }
  @try {
    [inv invoke];
  } @catch (NSException *e) {
    answer(id_, [NSString stringWithFormat:@"ERR %@: %@", e.name, e.reason]);
    return;
  }
  const char *r = sig.methodReturnType;
  id result = nil;
  switch (*r) {
    case '@': case '#': { __unsafe_unretained id o = nil; [inv getReturnValue:&o]; result = o; break; }
    case 'v': answer(id_, @"OK void"); return;
    case 'c': case 'B': { BOOL b; [inv getReturnValue:&b]; result = @(b); break; }
    case 'i': case 'I': case 's': case 'S': { int x; [inv getReturnValue:&x]; result = @(x); break; }
    case 'l': case 'L': case 'q': case 'Q': { long long x; [inv getReturnValue:&x]; result = @(x); break; }
    case 'f': { float x; [inv getReturnValue:&x]; result = @(x); break; }
    case 'd': { double x; [inv getReturnValue:&x]; result = @(x); break; }
    default: answer(id_, [NSString stringWithFormat:@"OK (%s)", r]); return;
  }
  if (result) { vars[@"_"] = result; vars[id_] = result; }
  answer(id_, [NSString stringWithFormat:@"OK %@ %@", result ? NSStringFromClass([result class]) : @"nil", brief(result)]);
}

static void classes(NSString *id_, NSString *prefix) {
  unsigned int n = 0;
  Class *all = objc_copyClassList(&n);
  int shown = 0;
  for (unsigned int i = 0; i < n && shown < 400; i++) {
    const char *name = class_getName(all[i]);
    if (prefix.length && strncmp(name, prefix.UTF8String, prefix.length) != 0) continue;
    answer(id_, [NSString stringWithFormat:@"CLASS %s", name]);
    shown++;
  }
  free(all);
  answer(id_, [NSString stringWithFormat:@"OK %d", shown]);
}

static void methods(NSString *id_, NSString *name) {
  Class c = NSClassFromString(name);
  if (!c) { answer(id_, @"ERR no class"); return; }
  for (int meta = 1; meta >= 0; meta--) {
    unsigned int n = 0;
    Method *m = class_copyMethodList(meta ? object_getClass(c) : c, &n);
    for (unsigned int i = 0; i < n; i++)
      answer(id_, [NSString stringWithFormat:@"%c %s %s", meta ? '+' : '-', sel_getName(method_getName(m[i])),
                                             method_getTypeEncoding(m[i]) ?: ""]);
    free(m);
  }
  answer(id_, [NSString stringWithFormat:@"OK %@ < %@", name, NSStringFromClass(class_getSuperclass(c))]);
}

// ---- Requests -----------------------------------------------------------------------------

static void handle(NSString *line) {
  NSArray<NSString *> *f = [line componentsSeparatedByString:@" "];
  if (f.count < 2 || f[0].length == 0 || f[0].length > 8) return;
  NSString *id_ = f[0], *verb = f[1], *arg = f.count > 2 ? f[2] : @"";
  if ([verb isEqualToString:@"OPEN"]) {
    answer(id_, openApp(arg));
  } else if ([verb isEqualToString:@"TIMER"]) {
    answer(id_, startTimer(arg));
  } else if ([verb isEqualToString:@"APPS"]) {
    listApps(id_);
  } else if ([verb isEqualToString:@"PROBE"]) {
    probe();
    answer(id_, @"OK");
  } else if ([verb isEqualToString:@"VOICES"]) {
    listVoices(id_);
  } else if ([verb isEqualToString:@"SAY"]) {
    NSUInteger skip = id_.length + 1 + verb.length + 1 + arg.length + 1;
    say(id_, arg, line.length > skip ? [line substringFromIndex:skip] : @"");
  } else if ([verb isEqualToString:@"SOUNDS"]) {
    sounds(id_);
  } else if ([verb isEqualToString:@"MSG"]) {
    message(id_, f);
  } else if ([verb isEqualToString:@"CLASSES"]) {
    classes(id_, arg);
  } else if ([verb isEqualToString:@"METHODS"]) {
    methods(id_, arg);
  } else if ([verb isEqualToString:@"LOAD"]) {
    answer(id_, dlopen(arg.fileSystemRepresentation, RTLD_NOW) ? @"OK" : [NSString stringWithFormat:@"ERR %s", dlerror()]);
  } else {
    answer(id_, @"ERR unknown request");
  }
}

static int openFifo(const char *path) {
  struct stat st;
  if (lstat(path, &st) != 0 || !S_ISFIFO(st.st_mode)) return -1;
  // Read and write: there is always a writer (this one), so a read waits instead of ending.
  return open(path, O_RDWR | O_CLOEXEC | O_NOFOLLOW);
}

int main(void) {
  @autoreleasepool {
    signal(SIGPIPE, SIG_IGN);
    int requests;
    // A root from a build of Pear without the assistant has no FIFOs: look again now and then.
    while ((requests = openFifo(kIn)) < 0 || (answers = openFifo(kOut)) < 0) {
      if (requests >= 0) close(requests);
      sleep(30);
    }
    logLine(@"pear-assistantd ready");
    // Requests are read on their own thread and handled on the main one, whose run loop the
    // speech synthesizer's callbacks need.
    [NSThread detachNewThreadWithBlock:^{
      NSMutableData *pending = [NSMutableData data];
      uint8_t buf[4096];
      for (;;) @autoreleasepool {
        ssize_t n = read(requests, buf, sizeof buf);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) exit(1);  // launchd starts it again
        [pending appendBytes:buf length:(NSUInteger)n];
        for (;;) {
          const uint8_t *bytes = pending.bytes;
          const uint8_t *nl = memchr(bytes, '\n', pending.length);
          if (!nl) break;
          NSUInteger len = (NSUInteger)(nl - bytes);
          NSString *line = [[NSString alloc] initWithBytes:bytes length:len encoding:NSUTF8StringEncoding];
          [pending replaceBytesInRange:NSMakeRange(0, len + 1) withBytes:NULL length:0];
          if (line) dispatch_async(dispatch_get_main_queue(), ^{ @autoreleasepool { handle(line); } });
        }
        if (pending.length > 8192) [pending setLength:0];
      }
    }];
    CFRunLoopRun();
    return 0;
  }
}
