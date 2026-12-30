#import <AppKit/AppKit.h>
#import <MediaPlayer/MediaPlayer.h>

// Keep Now Playing (with Album Artwork) and device notifications alive across sessions.
static void reportDevices() {
    @autoreleasepool {
        try { sendState(@{@"devices":devices()}); } catch(...) {}
    }
}
static void updateNowPlaying(NSDictionary *item) {
    MPRemoteCommand *seek=MPRemoteCommandCenter.sharedCommandCenter.changePlaybackPositionCommand;
    static std::atomic<unsigned long long> activeSession{0};
    static NSString *cachedArtworkPath = nil;
    static MPMediaItemArtwork *cachedArtwork = nil;

    activeSession=[item[@"session"] unsignedLongLongValue];
    seek.enabled=[item[@"seekable"] boolValue];
    static dispatch_once_t once;
    dispatch_once(&once,^{
        [seek addTargetWithHandler:^MPRemoteCommandHandlerStatus(MPRemoteCommandEvent *event){
            auto session=activeSession.load();
            if(!session) return MPRemoteCommandHandlerStatusCommandFailed;
            double seconds=((MPChangePlaybackPositionCommandEvent *)event).positionTime;
            dispatch_async(dispatch_get_main_queue(),^{
                sendState(@{@"command":@"seek",@"seconds":@(seconds),@"session":@(session)});
            });
            return MPRemoteCommandHandlerStatusSuccess;
        }];
    });
    MPNowPlayingInfoCenter *center=MPNowPlayingInfoCenter.defaultCenter;
    if(![item[@"title"] length]) {
        center.playbackState=MPNowPlayingPlaybackStateStopped;
        center.nowPlayingInfo=nil;
        cachedArtworkPath=nil;
        cachedArtwork=nil;
        return;
    }
    NSMutableDictionary *state=[@{
        MPMediaItemPropertyTitle:item[@"title"],
        MPMediaItemPropertyArtist:item[@"artist"] ?: @"",
        MPMediaItemPropertyAlbumTitle:item[@"album"] ?: @"",
        MPNowPlayingInfoPropertyElapsedPlaybackTime:item[@"time"] ?: @0,
        MPNowPlayingInfoPropertyPlaybackRate: [item[@"playing"] boolValue]?@1:@0
    } mutableCopy];
    if([item[@"duration"] doubleValue]>0) state[MPMediaItemPropertyPlaybackDuration]=item[@"duration"];

    id rawArtPath = item[@"artworkPath"];
    if([rawArtPath isKindOfClass:[NSString class]] && [(NSString *)rawArtPath length] > 0) {
        NSString *artPath = (NSString *)rawArtPath;
        if(![artPath isEqualToString:cachedArtworkPath]) {
            NSImage *img = [[NSImage alloc] initWithContentsOfFile:artPath];
            if(img && img.size.width > 0 && img.size.height > 0) {
                NSSize sz = img.size;
                cachedArtwork = [[MPMediaItemArtwork alloc] initWithBoundsSize:sz requestHandler:^NSImage * _Nonnull(CGSize) {
                    return img;
                }];
                cachedArtworkPath = [artPath copy];
            } else {
                cachedArtwork = nil;
                cachedArtworkPath = nil;
            }
        }
        if(cachedArtwork) state[MPMediaItemPropertyArtwork] = cachedArtwork;
    } else {
        cachedArtwork = nil;
        cachedArtworkPath = nil;
    }

    center.nowPlayingInfo=state;
    center.playbackState=[item[@"playing"] boolValue]?MPNowPlayingPlaybackStatePlaying:MPNowPlayingPlaybackStatePaused;
}
static int bridgeMain() {
    [NSApplication sharedApplication];
    [NSApp setActivationPolicy:NSApplicationActivationPolicyProhibited];
    auto commands=MPRemoteCommandCenter.sharedCommandCenter;
    NSDictionary *actions=@{@"play":commands.playCommand,@"pause":commands.pauseCommand,
        @"toggle":commands.togglePlayPauseCommand,@"next":commands.nextTrackCommand,
        @"previous":commands.previousTrackCommand};
    for(NSString *action in actions) {
        MPRemoteCommand *cmd=actions[action];
        cmd.enabled=YES;
        [cmd addTargetWithHandler:^MPRemoteCommandHandlerStatus(MPRemoteCommandEvent *event){
            dispatch_async(dispatch_get_main_queue(),^{sendState(@{@"command":action});});
            return MPRemoteCommandHandlerStatusSuccess;
        }];
    }
    AudioObjectPropertyAddress a{kAudioHardwarePropertyDevices,globalScope,0};
    AudioObjectAddPropertyListenerBlock(kAudioObjectSystemObject,&a,dispatch_get_main_queue(),
        ^(UInt32,const AudioObjectPropertyAddress *){reportDevices();});
    reportDevices();
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY,0),^{
        char *line=nullptr; size_t size=0;
        while(getline(&line,&size,stdin)>0) @autoreleasepool {
            NSData *data=[NSData dataWithBytes:line length:strlen(line)];
            NSDictionary *item=[NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
            if(item) dispatch_async(dispatch_get_main_queue(),^{
                if(item[@"probe"]) reportDevices();
                else updateNowPlaying(item);
            });
        }
        free(line);
        dispatch_async(dispatch_get_main_queue(),^{updateNowPlaying(@{});[NSApp terminate:nil];});
    });
    [NSApp run];
    return 0;
}
