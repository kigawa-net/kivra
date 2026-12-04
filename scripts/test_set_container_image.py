import unittest

from set_container_image import set_container_image

MANIFEST = """\
apiVersion: apps/v1
kind: Deployment
spec:
  template:
    spec:
      initContainers:
        - name: init
          image: curlimages/curl:8.10.1
      containers:
        - name: app
          image: harbor.kigawa.net/library/kivra:old
          env:
            - name: X
              value: "image: not-a-key"
"""


class SetContainerImageTest(unittest.TestCase):
    def test_replaces_the_first_container_image(self) -> None:
        updated = set_container_image(MANIFEST, "harbor.kigawa.net/library/kivra:new")
        self.assertIn("image: harbor.kigawa.net/library/kivra:new\n", updated)
        # The initContainer is untouched.
        self.assertIn("image: curlimages/curl:8.10.1", updated)
        # Nothing else changes.
        self.assertIn('value: "image: not-a-key"', updated)

    def test_fails_when_there_is_no_containers_key(self) -> None:
        with self.assertRaises(ValueError):
            set_container_image("kind: Deployment\n", "x")


if __name__ == "__main__":
    unittest.main()
