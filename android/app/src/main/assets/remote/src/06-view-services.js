  const remoteArt = createRemoteArt();
  document.documentElement.dataset.remoteArt = "1";
  const localBadges=createLocalBadges(fields=>call("library",fields),()=>JSON.stringify([device,libraryScope]));
