import identity from '../../../fdroid/repository.json';

export const fdroid = {
  ...identity,
  repositoryLink: `${identity.url}?fingerprint=${identity.fingerprint}`,
  installLink: `https://fdroid.link/#${new URLSearchParams({
    repo: identity.url, fingerprint: identity.fingerprint,
  })}`,
};
