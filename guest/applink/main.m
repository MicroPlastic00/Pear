// SPDX-License-Identifier: GPL-3.0-or-later
// An Android app's icon on the iOS Home Screen. One binary serves every such icon: Pear copies
// this bundle once per Android app the user picks (app/src/.../AppLinks.java), with that app's
// name, icon and package in Info.plist (PearAndroidPackage, PearLinkToken, PearLinkPort).
// Opened, it asks Pear over loopback (a guest 127.0.0.1 connect reaches Android's loopback) to
// start the Android app, then sends itself back to the Home Screen, so switching back to Pear
// shows iOS where the user left it.
#import <UIKit/UIKit.h>
#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

// Pear's answer, one byte: what the label says when it is not 1.
enum { LINK_FAILED = 0, LINK_STARTED = 1, LINK_NOT_INSTALLED = 2, LINK_REFUSED = 3 };

// What went wrong when Pear's answer is not there: the step and its error, for the label.
static NSString *trouble;

static uint8_t ask(NSString *package, NSString *token, int port) {
  trouble = nil;
  int fd = socket(AF_INET, SOCK_STREAM, 0);
  if (fd < 0) {
    trouble = [NSString stringWithFormat:@"socket: %s", strerror(errno)];
    return LINK_FAILED;
  }
  struct timeval wait = {4, 0};
  int one = 1;
  setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &wait, sizeof wait);
  setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &wait, sizeof wait);
  setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof one);
  struct sockaddr_in to = {.sin_len = sizeof(struct sockaddr_in), .sin_family = AF_INET, .sin_port = htons(port)};
  to.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
  uint8_t status = LINK_FAILED;
  if (connect(fd, (struct sockaddr *)&to, sizeof to) != 0) {
    trouble = [NSString stringWithFormat:@"connect to %d: %s", port, strerror(errno)];
  } else {
    NSData *line = [[NSString stringWithFormat:@"PEAR-LINK 1 %@ %@\n", token, package]
        dataUsingEncoding:NSUTF8StringEncoding];
    ssize_t sent = write(fd, line.bytes, line.length);
    if (sent != (ssize_t)line.length) {
      trouble = [NSString stringWithFormat:@"write: %s", sent < 0 ? strerror(errno) : "short"];
    } else {
      ssize_t got = read(fd, &status, 1);
      if (got != 1) {
        status = LINK_FAILED;
        trouble = [NSString stringWithFormat:@"no answer: %s", got < 0 ? strerror(errno) : "closed"];
      } else if (status == LINK_FAILED) {
        trouble = @"Pear could not start it";
      }
    }
  }
  close(fd);
  return status;
}

// Back to the Home Screen the way the Home gesture goes there. UIApplication's own -suspend,
// looked up by name; where it is missing, leaving does the same for the user.
static void goHome(void) {
  UIApplication *app = UIApplication.sharedApplication;
  SEL suspend = NSSelectorFromString(@"suspend");
  if ([app respondsToSelector:suspend]) {
    ((void (*)(id, SEL))[app methodForSelector:suspend])(app, suspend);
  } else {
    exit(0);
  }
}

@interface LinkScene : UIResponder <UIWindowSceneDelegate>
@property(nonatomic, strong) UIWindow *window;
@property(nonatomic, strong) UILabel *label;
@property(nonatomic) BOOL asking;
@end

@implementation LinkScene
- (void)scene:(UIScene *)scene willConnectToSession:(UISceneSession *)session
      options:(UISceneConnectionOptions *)options {
  self.window = [[UIWindow alloc] initWithWindowScene:(UIWindowScene *)scene];
  UIViewController *vc = [UIViewController new];
  vc.view.backgroundColor = UIColor.blackColor;
  self.label = [[UILabel alloc] initWithFrame:CGRectInset(vc.view.bounds, 24, 0)];
  self.label.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
  self.label.textAlignment = NSTextAlignmentCenter;
  self.label.numberOfLines = 0;
  self.label.textColor = UIColor.whiteColor;
  self.label.font = [UIFont systemFontOfSize:20 weight:UIFontWeightSemibold];
  [vc.view addSubview:self.label];
  self.window.rootViewController = vc;
  [self.window makeKeyAndVisible];
}

// Every time the icon is tapped: the first launch and each return from the background.
- (void)sceneDidBecomeActive:(UIScene *)scene {
  if (self.asking) return;
  self.asking = YES;
  NSBundle *bundle = NSBundle.mainBundle;
  NSString *package = [bundle objectForInfoDictionaryKey:@"PearAndroidPackage"];
  NSString *token = [bundle objectForInfoDictionaryKey:@"PearLinkToken"];
  NSNumber *port = [bundle objectForInfoDictionaryKey:@"PearLinkPort"];
  NSString *name = [bundle objectForInfoDictionaryKey:@"CFBundleDisplayName"] ?: package;
  self.label.text = name;
  if (![package isKindOfClass:NSString.class] || ![token isKindOfClass:NSString.class] ||
      ![port isKindOfClass:NSNumber.class]) {
    self.label.text = @"This icon is damaged. Add the app again in Pear's settings.";
    self.asking = NO;
    return;
  }
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
    uint8_t status = ask(package, token, port.intValue);
    dispatch_async(dispatch_get_main_queue(), ^{
      self.asking = NO;
      switch (status) {
        case LINK_STARTED: goHome(); return;
        case LINK_NOT_INSTALLED:
          self.label.text = [NSString stringWithFormat:@"%@ is not installed on Android.", name];
          return;
        case LINK_REFUSED:
          self.label.text = [NSString stringWithFormat:
              @"%@ is no longer on Pear's list. Add it again in Pear's settings, or remove this icon.", name];
          return;
        default:
          self.label.text = [NSString stringWithFormat:@"Pear did not answer (%@). Open %@ on Android.",
                                                       trouble ?: @"?", name];
      }
    });
  });
}
@end

@interface LinkDelegate : UIResponder <UIApplicationDelegate>
@end
@implementation LinkDelegate
- (UISceneConfiguration *)application:(UIApplication *)application
    configurationForConnectingSceneSession:(UISceneSession *)session
                                   options:(UISceneConnectionOptions *)options {
  UISceneConfiguration *config = [UISceneConfiguration configurationWithName:@"Default"
                                                                 sessionRole:session.role];
  config.delegateClass = LinkScene.class;
  return config;
}
@end

int main(int argc, char **argv) {
  @autoreleasepool { return UIApplicationMain(argc, argv, nil, NSStringFromClass(LinkDelegate.class)); }
}
