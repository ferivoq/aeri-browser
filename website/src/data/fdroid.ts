import identity from '../../../fdroid/repository.json';

export const fdroid = {
  ...identity,
  repositoryLink: `${identity.url}?fingerprint=${identity.fingerprint}`,
  installLink: `https://fdroid.link/#${identity.url}?fingerprint=${identity.fingerprint}`,
};
