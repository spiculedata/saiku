// The acceptance spec for spiculedata/saiku#2786. The tests named here prove the behaviour, and CI
// runs them. This check pins them and the code they rely on, so neither can go unnoticed.
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const read = (path) => {
  try {
    return readFileSync(join(root, path), 'utf8');
  } catch {
    return '';
  }
};

const claims = [
  ['C1', 'saiku-core/saiku-service/src/test/java/org/saiku/repository/FilesystemRepositoryManagerMovedDataDirTest.java', 'aNewAccountDoesNotGetTheHomeOfADeletedOne'],
  ['C1', 'saiku-core/saiku-service/src/test/java/org/saiku/service/user/UserServiceRemovalTest.java', 'theAccountStaysIfTheHomeCannotBeArchived'],
  ['C2', 'saiku-core/saiku-service/src/test/java/org/saiku/service/user/UserPreferencesTest.java', 'usernamesThatDifferInAnUnusualCharacterHaveTheirOwnDocument'],
  ['C2', 'saiku-core/saiku-service/src/test/java/org/saiku/service/user/UserPreferencesTest.java', 'aDocumentFromAnEarlierVersionIsFoundUnlessItIsInSomeoneElsesHome'],
  ['C3', 'saiku-launcher/src/test/java/org/saiku/launcher/it/RepositoryIT.java', 'anAbsentAndAnUnreadablePathGetTheSameAnswer'],
  ['C4', 'saiku-core/saiku-service/src/test/java/org/saiku/repository/FilesystemRepositoryManagerMovedDataDirTest.java', 'aPrivateFileStaysPrivateAfterTheDataDirectoryMoved'],
  ['C4', 'saiku-core/saiku-service/src/test/java/org/saiku/repository/FilesystemRepositoryManagerMovedDataDirTest.java', 'alsoWhenAnEarlierVersionHasAlreadyStartedInTheNewPlace'],
  ['C5', 'saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/quickstart/QuickstartWiringTest.java', 'theUploadHasItsAdminCheck'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2786 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2786: all criteria hold');
