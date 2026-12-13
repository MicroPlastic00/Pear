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
//
// Timers are the Clock's own (MobileTimer's MTTimerManager, served by mobiletimerd), so they
// show in the Clock app and ring as its timers do. Siri is not used.
#import <Foundation/Foundation.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <objc/message.h>
#include <objc/runtime.h>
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
    NSMutableData *pending = [NSMutableData data];
    uint8_t buf[4096];
    for (;;) @autoreleasepool {
      ssize_t n = read(requests, buf, sizeof buf);
      if (n < 0 && errno == EINTR) continue;
      if (n <= 0) return 1;  // launchd starts it again
      [pending appendBytes:buf length:(NSUInteger)n];
      for (;;) {
        const uint8_t *bytes = pending.bytes;
        const uint8_t *nl = memchr(bytes, '\n', pending.length);
        if (!nl) break;
        NSUInteger len = (NSUInteger)(nl - bytes);
        NSString *line = [[NSString alloc] initWithBytes:bytes length:len encoding:NSUTF8StringEncoding];
        [pending replaceBytesInRange:NSMakeRange(0, len + 1) withBytes:NULL length:0];
        if (line) @autoreleasepool { handle(line); }
      }
      if (pending.length > 8192) [pending setLength:0];
    }
  }
}
